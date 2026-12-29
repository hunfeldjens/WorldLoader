package eu.hunfeld.worldloader.world;

import eu.hunfeld.worldloader.model.ManagedWorld;
import eu.hunfeld.worldloader.model.WorldTypeMode;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Stream;

public final class DimensionPack {

    private static final String DEFAULT_LEVEL_NAME = "world";
    private static final String PACK_NAME = "worldloader";
    private static final String PACK_METADATA = """
            {
              "pack": {
                "description": "Dimensions managed by WorldLoader",
                "min_format": [107, 1],
                "max_format": [129, 0]
              }
            }
            """;

    private static final String AIR_DEFINITION = """
            {
              "type": "minecraft:overworld",
              "generator": {
                "type": "minecraft:flat",
                "settings": {
                  "biome": "minecraft:the_void",
                  "features": false,
                  "lakes": false,
                  "layers": [],
                  "structure_overrides": []
                }
              }
            }
            """;

    private static final String FLAT_DEFINITION = """
            {
              "type": "minecraft:overworld",
              "generator": {
                "type": "minecraft:flat",
                "settings": {
                  "biome": "minecraft:plains",
                  "features": true,
                  "lakes": false,
                  "layers": [
                    {"block": "minecraft:bedrock", "height": 1},
                    {"block": "minecraft:dirt", "height": 2},
                    {"block": "minecraft:grass_block", "height": 1}
                  ],
                  "structure_overrides": []
                }
              }
            }
            """;

    private static final String NORMAL_DEFINITION = """
            {
              "type": "minecraft:overworld",
              "generator": {
                "type": "minecraft:noise",
                "settings": "minecraft:overworld",
                "biome_source": {
                  "type": "minecraft:multi_noise",
                  "preset": "minecraft:overworld"
                }
              }
            }
            """;

    private final Path root;
    private final Path enabledRoot;
    private final Path disabledRoot;

    public DimensionPack(@NotNull final Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.enabledRoot = this.root.resolve("data");
        this.disabledRoot = this.root.resolve("disabled-dimensions");
    }

    @NotNull
    public static Path activeRoot(@NotNull final Path pluginDirectory) throws IOException {
        return levelDirectory(pluginDirectory).resolve("datapacks").resolve(PACK_NAME);
    }

    @NotNull
    public static Path levelDirectory(@NotNull final Path pluginDirectory) throws IOException {
        final Path serverDirectory = pluginDirectory.toAbsolutePath().normalize().getParent().getParent();
        final Path propertiesFile = serverDirectory.resolve("server.properties");
        String levelName = DEFAULT_LEVEL_NAME;
        if (Files.isRegularFile(propertiesFile, LinkOption.NOFOLLOW_LINKS)) {
            final Properties properties = new Properties();
            try (var reader = Files.newBufferedReader(propertiesFile, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            final String configured = properties.getProperty("level-name", DEFAULT_LEVEL_NAME).trim();
            if (!configured.isEmpty()) {
                levelName = configured;
            }
        }
        return serverDirectory.resolve(levelName).normalize();
    }

    @NotNull
    public static Path legacyWorldFolder(@NotNull final Path dimensionRoot, @NotNull final ManagedWorld world,
                                         final boolean startup) {
        final Path level = dimensionRoot.getParent();
        final String namespace = world.dimension().toLowerCase(Locale.ROOT);
        final String name = world.name().toLowerCase(Locale.ROOT);
        // Startup migration uses the main level name as a prefix. WorldCreator uses its Bukkit world name.
        final String legacyName = startup ? level.getFileName() + "_" + namespace + "_" + name
                : namespace.equals("minecraft") ? name : namespace + "_" + name;
        return level.resolveSibling(legacyName);
    }

    public synchronized void ensureStructure() throws IOException {
        rejectSymbolicComponents(root, root.resolve("pack.mcmeta"));
        Files.createDirectories(enabledRoot);
        Files.createDirectories(disabledRoot);
        writeAtomically(root.resolve("pack.mcmeta"), PACK_METADATA);
    }

    public synchronized void enable(@NotNull final ManagedWorld world) throws IOException {
        ensureStructure();
        writeAtomically(enabledPath(world), definition(world.type()));
        rejectSymbolicComponents(root, disabledPath(world));
        Files.deleteIfExists(disabledPath(world));
        removeEmptyParents(disabledPath(world).getParent(), disabledRoot);
    }

    public synchronized void disable(@NotNull final ManagedWorld world) throws IOException {
        ensureStructure();
        writeAtomically(disabledPath(world), definition(world.type()));
        rejectSymbolicComponents(root, enabledPath(world));
        Files.deleteIfExists(enabledPath(world));
        removeEmptyParents(enabledPath(world).getParent(), enabledRoot);
    }

    public synchronized void delete(@NotNull final String dimension, @NotNull final String world) throws IOException {
        final Path enabled = enabledPath(dimension, world);
        final Path disabled = disabledPath(dimension, world);
        rejectSymbolicComponents(root, enabled);
        rejectSymbolicComponents(root, disabled);
        Files.deleteIfExists(enabled);
        Files.deleteIfExists(disabled);
        removeEmptyParents(enabled.getParent(), enabledRoot);
        removeEmptyParents(disabled.getParent(), disabledRoot);
    }

    public synchronized void deleteDimension(@NotNull final String dimension) throws IOException {
        deleteTree(enabledRoot, enabledRoot.resolve(lower(dimension)).resolve("dimension"));
        deleteTree(disabledRoot, disabledRoot.resolve(lower(dimension)));
        removeEmptyParents(enabledRoot.resolve(lower(dimension)), enabledRoot);
    }

    private Path enabledPath(final ManagedWorld world) {
        return enabledPath(world.dimension(), world.name());
    }

    private Path disabledPath(final ManagedWorld world) {
        return disabledPath(world.dimension(), world.name());
    }

    private Path enabledPath(final String dimension, final String world) {
        return enabledRoot.resolve(lower(dimension)).resolve("dimension").resolve(lower(world) + ".json").normalize();
    }

    private Path disabledPath(final String dimension, final String world) {
        return disabledRoot.resolve(lower(dimension)).resolve(lower(world) + ".json").normalize();
    }

    private static String definition(final WorldTypeMode type) {
        return switch (type) {
            case AIR -> AIR_DEFINITION;
            case FLAT -> FLAT_DEFINITION;
            case NORMAL -> NORMAL_DEFINITION;
        };
    }

    private void writeAtomically(final Path target, final String content) throws IOException {
        rejectSymbolicComponents(root, target);
        Files.createDirectories(target.getParent());
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Symbolic dimension definition is not supported: " + target);
        }
        final Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        if (Files.isSymbolicLink(temporary)) {
            throw new IOException("Symbolic temporary definition is not supported: " + temporary);
        }
        Files.writeString(temporary, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException exception) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTree(final Path allowedRoot, final Path target) throws IOException {
        final Path normalizedRoot = allowedRoot.toAbsolutePath().normalize();
        final Path normalizedTarget = target.toAbsolutePath().normalize();
        if (normalizedTarget.equals(normalizedRoot) || !normalizedTarget.startsWith(normalizedRoot)) {
            throw new IOException("Unsafe datapack deletion target rejected: " + target);
        }
        rejectSymbolicComponents(normalizedRoot, normalizedTarget);
        if (Files.notExists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(normalizedTarget)) {
            throw new IOException("Symbolic datapack directory is not supported: " + normalizedTarget);
        }
        try (Stream<Path> paths = Files.walk(normalizedTarget)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new IOException("Symbolic datapack entry is not supported: " + path);
                }
                Files.delete(path);
            }
        }
    }

    private static void rejectSymbolicComponents(final Path root, final Path target) throws IOException {
        final Path normalizedRoot = root.toAbsolutePath().normalize();
        final Path normalizedTarget = target.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(normalizedRoot)) {
            throw new IOException("Datapack path escaped its root: " + target);
        }
        Path current = normalizedRoot;
        while (true) {
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Symbolic datapack path is not supported: " + current);
            }
            if (current.equals(normalizedTarget)) {
                return;
            }
            final int nextName = current.getNameCount() - normalizedRoot.getNameCount();
            current = current.resolve(normalizedRoot.relativize(normalizedTarget).getName(nextName));
        }
    }

    private static void removeEmptyParents(final Path start, final Path stop) throws IOException {
        Path current = start;
        while (current != null && !current.equals(stop) && current.startsWith(stop)) {
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                current = current.getParent();
                continue;
            }
            try (Stream<Path> children = Files.list(current)) {
                if (children.findAny().isPresent()) {
                    return;
                }
            }
            Files.delete(current);
            current = current.getParent();
        }
    }

    private static String lower(final String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
