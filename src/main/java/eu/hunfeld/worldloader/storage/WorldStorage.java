package eu.hunfeld.worldloader.storage;

import eu.hunfeld.worldloader.model.ManagedWorld;
import eu.hunfeld.worldloader.model.WorldTypeMode;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

public final class WorldStorage {

    public enum LegacyCopy {
        COPIED, SOURCE_MISSING, SOURCE_INVALID, TARGET_EXISTS
    }

    private static final String LEGACY_IMPORT = ".worldloader-legacy";
    private static final String LEGACY_MARKER = ".worldloader-import-id";
    private static final List<String> LEGACY_DATA_FOLDERS = List.of("region", "entities", "poi", "data");
    private static final Pattern REGION_FILE = Pattern.compile("r\\.-?[0-9]+\\.-?[0-9]+\\.mca");
    private static final int MAX_IMPORT_DEPTH = 16;
    private static final int MAX_LEVEL_DATA_BYTES = 16 * 1024 * 1024;
    private static final int NBT_COMPOUND_TAG = 10;
    private static final int REGION_HEADER_BYTES = 8192;
    private static final long FREE_SPACE_RESERVE = 256L * 1024 * 1024;
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;

    public record Snapshot(Set<String> dimensions, List<ManagedWorld> worlds,
                           Set<String> startupDisabledWorlds, Set<String> pendingInitializations,
                           Set<String> pendingWorldDeletions, Set<String> pendingDimensionDeletions) {

        public Snapshot {
            dimensions = Set.copyOf(dimensions);
            worlds = List.copyOf(worlds);
            startupDisabledWorlds = Set.copyOf(startupDisabledWorlds);
            pendingInitializations = Set.copyOf(pendingInitializations);
            pendingWorldDeletions = Set.copyOf(pendingWorldDeletions);
            pendingDimensionDeletions = Set.copyOf(pendingDimensionDeletions);
        }

        @NotNull
        public static Snapshot empty() {
            return new Snapshot(Set.of(), List.of(), Set.of(), Set.of(), Set.of(), Set.of());
        }
    }

    public record DiskSnapshot(Map<String, String> dimensions, Map<String, Map<String, String>> worlds) {
    }

    private static final int SCHEMA_VERSION = 2;

    private final Path file;
    private final Logger logger;
    private final ExecutorService executor;

    public WorldStorage(@NotNull final Path file, @NotNull final Logger logger) {
        this.file = file;
        this.logger = logger;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            final Thread thread = new Thread(runnable, "WorldLoader-Storage");
            thread.setDaemon(true);
            return thread;
        });
    }

    @NotNull
    public CompletableFuture<Snapshot> load() {
        return CompletableFuture.supplyAsync(() -> readBlocking(file), executor);
    }

    @NotNull
    public static Snapshot readBlocking(@NotNull final Path file) {
        if (Files.notExists(file)) {
            return Snapshot.empty();
        }
        if (Files.isSymbolicLink(file)) {
            throw new StorageException("Symbolic storage files are not supported: " + file);
        }
        final YamlConfiguration json = new YamlConfiguration();
        try {
            json.load(file.toFile());
        } catch (final IOException | InvalidConfigurationException exception) {
            throw new StorageException("storage.json could not be read", exception);
        }

        final Set<String> dimensions = new HashSet<>();
        final List<ManagedWorld> worlds = new ArrayList<>();
        final Set<String> startupDisabled = new HashSet<>();
        final Set<String> pendingInitializations = new HashSet<>();
        for (final Map<?, ?> dimensionEntry : json.getMapList("dimensions")) {
            final Object rawName = dimensionEntry.get("name");
            if (!(rawName instanceof String dimension) || dimension.isBlank()) {
                continue;
            }
            dimensions.add(dimension);
            final Object rawWorlds = dimensionEntry.get("worlds");
            if (!(rawWorlds instanceof List<?> worldEntries)) {
                continue;
            }
            for (final Object entry : worldEntries) {
                if (!(entry instanceof Map<?, ?> worldEntry)) {
                    continue;
                }
                final Object rawWorldName = worldEntry.get("name");
                final Object rawType = worldEntry.get("type");
                if (!(rawWorldName instanceof String worldName) || !(rawType instanceof String typeName)) {
                    continue;
                }
                WorldTypeMode.parse(typeName).ifPresent(type -> {
                    final ManagedWorld world = new ManagedWorld(dimension, worldName, type);
                    worlds.add(world);
                    if (Boolean.FALSE.equals(worldEntry.get("startupEnabled"))) {
                        startupDisabled.add(world.lookupKey());
                    }
                    if (Boolean.TRUE.equals(worldEntry.get("initializationPending"))) {
                        pendingInitializations.add(world.lookupKey());
                    }
                });
            }
        }
        return new Snapshot(dimensions, worlds, startupDisabled, pendingInitializations,
                Set.copyOf(json.getStringList("pendingDeletions.worlds")),
                Set.copyOf(json.getStringList("pendingDeletions.dimensions")));
    }

    @NotNull
    public CompletableFuture<DiskSnapshot> scan(@NotNull final Path root) {
        return CompletableFuture.supplyAsync(() -> {
            final Map<String, String> dimensions = new HashMap<>();
            final Map<String, Map<String, String>> worlds = new HashMap<>();
            try {
                if (Files.isSymbolicLink(root)) {
                    throw new StorageException("Symbolic world-root links are not supported: " + root);
                }
                Files.createDirectories(root);
                try (Stream<Path> dimensionPaths = Files.list(root)) {
                    dimensionPaths.forEach(dimensionPath -> {
                        if (Files.isSymbolicLink(dimensionPath)) {
                            throw new StorageException("Symbolic dimension links are not supported: " + dimensionPath);
                        }
                        if (!Files.isDirectory(dimensionPath, LinkOption.NOFOLLOW_LINKS)) {
                            return;
                        }
                        final String dimension = dimensionPath.getFileName().toString();
                        final String dimensionKey = dimension.toLowerCase(java.util.Locale.ROOT);
                        final String previousDimension = dimensions.putIfAbsent(dimensionKey, dimension);
                        if (previousDimension != null && !previousDimension.equals(dimension)) {
                            throw new StorageException("Case-insensitive dimension collision: "
                                    + previousDimension + " / " + dimension);
                        }
                        final Map<String, String> dimensionWorlds = new HashMap<>();
                        try (Stream<Path> worldPaths = Files.list(dimensionPath)) {
                            worldPaths.forEach(worldPath -> {
                                if (Files.isSymbolicLink(worldPath)) {
                                    throw new StorageException("Symbolic world links are not supported: " + worldPath);
                                }
                                if (!Files.isDirectory(worldPath, LinkOption.NOFOLLOW_LINKS)) {
                                    return;
                                }
                                final String world = worldPath.getFileName().toString();
                                final String worldKey = world.toLowerCase(java.util.Locale.ROOT);
                                final String previousWorld = dimensionWorlds.putIfAbsent(worldKey, world);
                                if (previousWorld != null && !previousWorld.equals(world)) {
                                    throw new StorageException("Case-insensitive world collision in " + dimension
                                            + ": " + previousWorld + " / " + world);
                                }
                            });
                        } catch (final IOException exception) {
                            throw new StorageException("Dimension directory could not be read: " + dimensionPath, exception);
                        }
                        worlds.put(dimension.toLowerCase(java.util.Locale.ROOT), Map.copyOf(dimensionWorlds));
                    });
                }
            } catch (final IOException exception) {
                throw new StorageException("World directory could not be read: " + root, exception);
            }
            return new DiskSnapshot(Map.copyOf(dimensions), Map.copyOf(worlds));
        }, executor);
    }

    @NotNull
    public CompletableFuture<Void> createDirectory(@NotNull final Path directory) {
        return CompletableFuture.runAsync(() -> {
            try {
                if (Files.isSymbolicLink(directory)) {
                    throw new StorageException("Symbolic directory links are not supported: " + directory);
                }
                Files.createDirectories(directory);
            } catch (final IOException exception) {
                throw new StorageException("Directory could not be created: " + directory, exception);
            }
        }, executor);
    }

    @NotNull
    public CompletableFuture<List<String>> scanWorldNames(@NotNull final Path dimension, final boolean requireLevelDat) {
        return CompletableFuture.supplyAsync(() -> {
            if (!Files.isDirectory(dimension, LinkOption.NOFOLLOW_LINKS)) {
                return List.of();
            }
            try (Stream<Path> paths = Files.list(dimension)) {
                return paths
                        .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                        .filter(path -> !requireLevelDat || Files.isRegularFile(path.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS))
                        .map(path -> path.getFileName().toString())
                        .sorted(String.CASE_INSENSITIVE_ORDER)
                        .toList();
            } catch (final IOException exception) {
                throw new StorageException("Dimension could not be imported: " + dimension, exception);
            }
        }, executor);
    }

    @NotNull
    public CompletableFuture<LegacyCopy> copyLegacyWorld(@NotNull final Path source,
                                                         @NotNull final Path target,
                                                         @NotNull final Path legacyFolder) {
        return CompletableFuture.supplyAsync(() -> {
            rejectSymbolicComponents(source.getParent().getParent(), source);
            if (Files.notExists(source, NO_LINKS)) {
                return LegacyCopy.SOURCE_MISSING;
            }
            final Path dimensions = target.getParent().getParent();
            rejectSymbolicComponents(dimensions.getParent(), target);
            try {
                if (!Files.isDirectory(source, NO_LINKS)
                        || !hasLegacyLevelData(source.resolve("level.dat"))
                        || !hasLegacyRegions(source)) {
                    return LegacyCopy.SOURCE_INVALID;
                }
                if (existsIgnoringCase(target) || existsIgnoringCase(legacyFolder)
                        || (!Files.exists(target.getParent(), NO_LINKS) && existsIgnoringCase(target.getParent()))) {
                    return LegacyCopy.TARGET_EXISTS;
                }
                Files.createDirectories(target.getParent());
                final Path temporary = Files.createTempDirectory(target.getParent(), ".worldloader-import-");
                try {
                    final Path legacy = Files.createDirectory(temporary.resolve(LEGACY_IMPORT));
                    final String importId = UUID.randomUUID().toString();
                    Files.writeString(temporary.resolve(LEGACY_MARKER), importId, StandardOpenOption.CREATE_NEW);
                    Files.writeString(legacy.resolve(LEGACY_MARKER), importId, StandardOpenOption.CREATE_NEW);
                    copyImportFile(source.resolve("level.dat"), legacy.resolve("level.dat"));
                    for (final String folder : LEGACY_DATA_FOLDERS) {
                        final Path data = source.resolve(folder);
                        if (!Files.notExists(data, NO_LINKS)) {
                            copyImportTree(data, legacy.resolve(folder));
                        }
                    }
                    if (existsIgnoringCase(target)) {
                        return LegacyCopy.TARGET_EXISTS;
                    }
                    Files.move(temporary, target);
                    return LegacyCopy.COPIED;
                } finally {
                    deleteDirectoryBlocking(dimensions, temporary);
                }
            } catch (final IOException exception) {
                throw new StorageException("Legacy world could not be copied", exception);
            }
        }, executor);
    }

    @NotNull
    public CompletableFuture<Void> prepareLegacyWorld(@NotNull final Path target,
                                                       @NotNull final Path legacyFolder) {
        return CompletableFuture.runAsync(() -> {
            try {
                prepareLegacyWorldBlocking(target, legacyFolder);
            } catch (final IOException exception) {
                throw new StorageException("Legacy world could not be prepared for server migration", exception);
            }
        }, executor);
    }

    public static void prepareLegacyWorldBlocking(@NotNull final Path target,
                                                   @NotNull final Path legacyFolder) throws IOException {
        final Path marker = target.resolve(LEGACY_MARKER);
        if (Files.notExists(marker, NO_LINKS)) {
            return;
        }
        rejectSymbolicComponents(target.getParent().getParent().getParent(), marker);
        final Path staged = target.resolve(LEGACY_IMPORT);
        if (!Files.notExists(staged, NO_LINKS)) {
            if (!Files.isDirectory(staged, NO_LINKS) || hasMismatchedImportMarkers(marker, staged)) {
                throw new IOException("Invalid staged legacy world: " + target);
            }
            if (existsIgnoringCase(legacyFolder)) {
                throw new IOException("Legacy migration folder already exists: " + legacyFolder);
            }
            Files.move(staged, legacyFolder);
        } else if (existsIgnoringCase(legacyFolder)) {
            if (!Files.isDirectory(legacyFolder, NO_LINKS) || hasMismatchedImportMarkers(marker, legacyFolder)) {
                throw new IOException("Legacy migration folder already exists: " + legacyFolder);
            }
        } else if (hasLegacyRegions(target)) {
            Files.delete(marker);
        } else {
            throw new IOException("Legacy migration data is missing: " + target);
        }
    }

    private static boolean hasMismatchedImportMarkers(final Path marker, final Path folder) throws IOException {
        final Path folderMarker = folder.resolve(LEGACY_MARKER);
        return !Files.isRegularFile(marker, NO_LINKS) || !Files.isRegularFile(folderMarker, NO_LINKS)
                || Files.size(marker) != 36 || Files.size(folderMarker) != 36
                || Files.mismatch(marker, folderMarker) != -1;
    }

    private static boolean existsIgnoringCase(final Path target) throws IOException {
        if (Files.notExists(target.getParent(), NO_LINKS)) {
            return false;
        }
        try (Stream<Path> paths = Files.list(target.getParent())) {
            final String name = target.getFileName().toString();
            return paths.anyMatch(path -> path.getFileName().toString().equalsIgnoreCase(name));
        }
    }

    private static boolean hasLegacyRegions(final Path world) throws IOException {
        final Path regions = world.resolve("region");
        if (!Files.isDirectory(regions, NO_LINKS)) {
            return false;
        }
        try (Stream<Path> paths = Files.list(regions)) {
            for (final Path path : (Iterable<Path>) paths::iterator) {
                if (REGION_FILE.matcher(path.getFileName().toString()).matches()
                        && Files.isRegularFile(path, NO_LINKS) && Files.size(path) > REGION_HEADER_BYTES) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean hasLegacyLevelData(final Path levelData) {
        if (!Files.isRegularFile(levelData, NO_LINKS)) {
            return false;
        }
        try (var file = Files.newInputStream(levelData, NO_LINKS);
             var input = new GZIPInputStream(file)) {
            return input.read() == NBT_COMPOUND_TAG && input.skip(MAX_LEVEL_DATA_BYTES) < MAX_LEVEL_DATA_BYTES;
        } catch (final IOException exception) {
            return false;
        }
    }

    private static void copyImportTree(final Path source, final Path target) throws IOException {
        if (!Files.isDirectory(source, NO_LINKS)) {
            throw new IOException("Invalid world data directory: " + source);
        }
        Files.walkFileTree(source, Set.of(), MAX_IMPORT_DEPTH, new SimpleFileVisitor<>() {
            @Override
            public @NotNull FileVisitResult preVisitDirectory(@NotNull final Path directory,
                                                            @NotNull final BasicFileAttributes attributes)
                    throws IOException {
                Files.createDirectory(target.resolve(source.relativize(directory)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public @NotNull FileVisitResult visitFile(@NotNull final Path file,
                                                    @NotNull final BasicFileAttributes attributes)
                    throws IOException {
                if (!attributes.isRegularFile()) {
                    throw new IOException("Unsupported world data entry: " + file);
                }
                copyImportFile(file, target.resolve(source.relativize(file)));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void copyImportFile(final Path source, final Path target) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("World copy was interrupted");
        }
        if (Files.size(source) > Files.getFileStore(target.getParent()).getUsableSpace() - FREE_SPACE_RESERVE) {
            throw new IOException("Insufficient free disk space for world import");
        }
        try (var input = Files.newInputStream(source, NO_LINKS)) {
            Files.copy(input, target);
        }
    }

    @NotNull
    public CompletableFuture<Void> save(@NotNull final Snapshot snapshot) {
        return CompletableFuture.runAsync(() -> write(snapshot), executor);
    }

    @NotNull
    public CompletableFuture<Void> deleteDirectory(@NotNull final Path root, @NotNull final Path target) {
        return CompletableFuture.runAsync(() -> deleteDirectoryBlocking(root, target), executor);
    }

    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2L, java.util.concurrent.TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (final InterruptedException exception) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void logFailure(@NotNull final Throwable throwable) {
        final Throwable cause = throwable.getCause() == null ? throwable : throwable.getCause();
        logger.log(Level.SEVERE, cause.getMessage(), cause);
    }

    private void write(final Snapshot snapshot) {
        writeBlocking(file, snapshot);
    }

    public static void writeBlocking(@NotNull final Path file, @NotNull final Snapshot snapshot) {
        final String json = toJson(snapshot);
        final Path parent = file.getParent();
        final Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(parent);
            if (Files.isSymbolicLink(file) || Files.isSymbolicLink(temporary)) {
                throw new IOException("Symbolic storage files are not supported: " + file);
            }
            Files.writeString(temporary, json, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException exception) {
            throw new StorageException("storage.json could not be saved", exception);
        }
    }

    public static void deleteDirectoryBlocking(@NotNull final Path root, @NotNull final Path target) {
        final Path normalizedRoot = root.toAbsolutePath().normalize();
        final Path normalizedTarget = target.toAbsolutePath().normalize();
        if (normalizedTarget.equals(normalizedRoot) || !normalizedTarget.startsWith(normalizedRoot)) {
            throw new StorageException("Unsafe deletion target rejected: " + target);
        }
        rejectSymbolicComponents(normalizedRoot, normalizedTarget);
        if (Files.notExists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(normalizedTarget)) {
            throw new StorageException("Symbolic deletion target is not supported: " + target);
        }
        try (Stream<Path> paths = Files.walk(normalizedTarget)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new StorageException("Symbolic deletion entry is not supported: " + path);
                }
                Files.delete(path);
            }
        } catch (final IOException exception) {
            throw new StorageException("Directory could not be deleted: " + target, exception);
        }
    }

    private static void rejectSymbolicComponents(final Path root, final Path target) {
        Path current = root;
        while (current != null && current.startsWith(root) && target.startsWith(current)) {
            if (Files.isSymbolicLink(current)) {
                throw new StorageException("Symbolic deletion path is not supported: " + current);
            }
            if (current.equals(target)) {
                return;
            }
            final int nextName = current.getNameCount() - root.getNameCount();
            if (nextName < 0 || nextName >= root.relativize(target).getNameCount()) {
                return;
            }
            current = current.resolve(root.relativize(target).getName(nextName));
        }
    }

    private static String toJson(final Snapshot snapshot) {
        final Map<String, List<ManagedWorld>> byDimension = new HashMap<>();
        snapshot.dimensions().forEach(dimension -> byDimension.put(dimension, new ArrayList<>()));
        for (final ManagedWorld world : snapshot.worlds()) {
            byDimension.computeIfAbsent(world.dimension(), ignored -> new ArrayList<>()).add(world);
        }

        final List<String> dimensions = byDimension.keySet().stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        final StringBuilder json = new StringBuilder(256).append("{\n  \"schemaVersion\": ")
                .append(SCHEMA_VERSION).append(",\n  \"dimensions\": [");
        for (int dimensionIndex = 0; dimensionIndex < dimensions.size(); dimensionIndex++) {
            final String dimension = dimensions.get(dimensionIndex);
            if (dimensionIndex > 0) {
                json.append(',');
            }
            json.append("\n    {\"name\": \"").append(escape(dimension)).append("\", \"worlds\": [");
            final List<ManagedWorld> worlds = byDimension.get(dimension).stream()
                    .sorted(Comparator.comparing(ManagedWorld::name, String.CASE_INSENSITIVE_ORDER)).toList();
            for (int worldIndex = 0; worldIndex < worlds.size(); worldIndex++) {
                final ManagedWorld world = worlds.get(worldIndex);
                if (worldIndex > 0) {
                    json.append(',');
                }
                json.append("{\"name\": \"").append(escape(world.name()))
                        .append("\", \"type\": \"").append(world.type().configName())
                        .append("\", \"startupEnabled\": ")
                        .append(!snapshot.startupDisabledWorlds().contains(world.lookupKey()))
                        .append(", \"initializationPending\": ")
                        .append(snapshot.pendingInitializations().contains(world.lookupKey())).append('}');
            }
            json.append("]}");
        }
        json.append("\n  ],\n  \"pendingDeletions\": {\n    \"worlds\": [");
        appendStringArray(json, snapshot.pendingWorldDeletions());
        json.append("],\n    \"dimensions\": [");
        appendStringArray(json, snapshot.pendingDimensionDeletions());
        return json.append("]\n  }\n}\n").toString();
    }

    private static void appendStringArray(final StringBuilder json, final Set<String> values) {
        int index = 0;
        for (final String value : values.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList()) {
            if (index++ > 0) {
                json.append(',');
            }
            json.append('\"').append(escape(value)).append('\"');
        }
    }

    private static String escape(final String value) {
        final StringBuilder escaped = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            final char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> escaped.append(character);
            }
        }
        return escaped.toString();
    }

    static final class StorageException extends RuntimeException {
        StorageException(final String message) {
            super(message);
        }

        StorageException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }
}
