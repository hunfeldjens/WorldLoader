package eu.hunfeld.worldloader.world;

import eu.hunfeld.worldloader.WorldLoader;
import eu.hunfeld.worldloader.config.PluginSettings;
import eu.hunfeld.worldloader.model.ManagedWorld;
import eu.hunfeld.worldloader.model.WorldTypeMode;
import eu.hunfeld.worldloader.platform.PlatformScheduler;
import eu.hunfeld.worldloader.storage.WorldStorage;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Pattern;

public final class WorldManager {

    public enum Status {
        SUCCESS,
        RESTART_REQUIRED,
        ALREADY_EXISTS,
        ALREADY_LOADED,
        MISSING,
        IN_USE,
        BLOCKED,
        IMPORT_SOURCE_MISSING,
        IMPORT_SOURCE_INVALID,
        IMPORT_ROOT_INVALID,
        IMPORT_LOAD_FAILED,
        FAILED,
        EMPTY
    }

    public record Result(@NotNull Status status, @NotNull String actualName,
                         @Nullable ManagedWorld world, int count) {

        static Result of(@NotNull final Status status, @NotNull final String actualName) {
            return new Result(status, actualName, null, 0);
        }

        static Result of(@NotNull final Status status, @NotNull final ManagedWorld world) {
            return new Result(status, world.id(), world, 0);
        }

        @NotNull
        public ManagedWorld requireWorld() {
            if (world == null) {
                throw new IllegalStateException("Result does not contain a managed world");
            }
            return world;
        }
    }

    private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int ENABLED_FIRE_SPREAD_RADIUS = 128;
    private static final Set<String> BUILTIN_WORLD_NAMES = Set.of("overworld", "the_nether", "the_end");

    private final Object registryLock = new Object();
    private final WorldLoader plugin;
    private final WorldStorage storage;
    private final PlatformScheduler scheduler;
    private final Path root;
    private final Map<String, String> dimensions = new ConcurrentHashMap<>();
    private final Map<String, ManagedWorld> worlds = new ConcurrentHashMap<>();
    private final Map<NamespacedKey, ManagedWorld> worldsByPaperKey = new ConcurrentHashMap<>();
    private final Map<String, String> diskDimensions = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> diskWorlds = new ConcurrentHashMap<>();
    private final Map<String, Set<UUID>> playersByWorld = new ConcurrentHashMap<>();
    private final Map<String, Long> lastEmptySince = new ConcurrentHashMap<>();
    private final Set<String> runtimeLoaded = ConcurrentHashMap.newKeySet();
    private final Set<String> startupDisabled = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingInitializations = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingWorldDeletions = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingDimensionDeletions = ConcurrentHashMap.newKeySet();
    private final Set<String> operations = ConcurrentHashMap.newKeySet();
    private final Set<String> automaticallyDisabled = ConcurrentHashMap.newKeySet();
    private final Set<String> automaticReenableRequested = ConcurrentHashMap.newKeySet();

    private boolean importingLegacyWorld;
    private volatile PluginSettings settings;
    private volatile DimensionPack dimensionPack;
    private volatile boolean ready;
    private volatile PlatformScheduler.TaskHandle idleTask;

    public WorldManager(@NotNull final WorldLoader plugin, @NotNull final WorldStorage storage,
                        @NotNull final PlatformScheduler scheduler, @NotNull final PluginSettings settings,
                        @NotNull final Path root) {
        this.plugin = plugin;
        this.storage = storage;
        this.scheduler = scheduler;
        this.settings = settings;
        this.root = root;
    }

    @NotNull
    public CompletableFuture<Void> initialize() {
        final CompletableFuture<DimensionPack> packFuture = scheduler.supplyAsync(() -> {
            try {
                final DimensionPack pack = new DimensionPack(DimensionPack.activeRoot(plugin.getDataFolder().toPath()));
                pack.ensureStructure();
                return pack;
            } catch (final IOException exception) {
                throw new CompletionException(exception);
            }
        });

        return storage.load().thenCombine(storage.scan(root), InitializationData::new)
                .thenCombine(packFuture, (data, pack) -> {
                    dimensionPack = pack;
                    loadRegistry(data.snapshot(), data.disk());
                    return null;
                })
                .thenCompose(ignored -> discoverRuntimeState())
                .thenCompose(ignored -> initializeCreatedWorlds())
                .thenRun(() -> ready = true);
    }

    public boolean isInitializing() {
        return !ready;
    }

    @NotNull
    public Path root() {
        return root;
    }

    public void updateSettings(@NotNull final PluginSettings settings) {
        this.settings = settings;
    }

    public synchronized void startIdleTask() {
        stopIdleTask();
        if (ready && settings.autoUnloadEnabled()) {
            idleTask = scheduler.runGlobalAtFixedRate(this::unloadIdleWorlds,
                    settings.checkIntervalTicks(), settings.checkIntervalTicks());
        }
    }

    public synchronized void stopIdleTask() {
        if (idleTask != null) {
            idleTask.cancel();
            idleTask = null;
        }
    }

    public void stop() {
        stopIdleTask();
        storage.close();
    }

    public boolean validName(@NotNull final String name) {
        return VALID_NAME.matcher(name).matches();
    }

    @NotNull
    public Optional<ManagedWorld> findWorld(@NotNull final String id) {
        final String[] parts = splitId(id);
        return parts == null ? Optional.empty() : Optional.ofNullable(worlds.get(ManagedWorld.lookupKey(parts[0], parts[1])));
    }

    @Nullable
    public String[] splitId(@NotNull final String id) {
        final int separator = id.indexOf(':');
        if (separator <= 0 || separator != id.lastIndexOf(':') || separator == id.length() - 1) {
            return null;
        }
        final String dimension = id.substring(0, separator);
        final String world = id.substring(separator + 1);
        return validName(dimension) && validName(world) ? new String[]{dimension, world} : null;
    }

    public boolean isBlocked(@NotNull final String dimension, @Nullable final String world) {
        return settings.isBlocked(dimension, world);
    }

    @NotNull
    public Optional<String> blockedTargetInDimension(@NotNull final String dimension) {
        if (settings.isBlocked(dimension, null)) {
            return Optional.of(dimension);
        }
        final Map<String, String> diskNames = diskWorlds.get(lower(dimension));
        if (diskNames != null) {
            for (final String world : diskNames.values()) {
                if (settings.isBlocked(dimension, world)) {
                    return Optional.of(dimension + ':' + world);
                }
            }
        }
        return worlds.values().stream()
                .filter(world -> world.dimension().equalsIgnoreCase(dimension))
                .filter(world -> settings.isBlocked(world.dimension(), world.name()))
                .map(ManagedWorld::id)
                .findFirst();
    }

    @NotNull
    public CompletableFuture<Result> createDimension(@NotNull final String requestedName) {
        if (settings.isBlocked(requestedName, null)) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, requestedName));
        }
        final String lookup = lower(requestedName);
        synchronized (registryLock) {
            final String collision = dimensionCollision(lookup);
            if (collision != null) {
                return CompletableFuture.completedFuture(Result.of(Status.ALREADY_EXISTS, collision));
            }
            dimensions.put(lookup, requestedName);
            diskDimensions.put(lookup, requestedName);
            diskWorlds.put(lookup, new ConcurrentHashMap<>());
        }
        return storage.createDirectory(dimensionPath(requestedName))
                .thenCompose(ignored -> saveSnapshot())
                .handle((ignored, throwable) -> {
                    if (throwable == null) {
                        return Result.of(Status.SUCCESS, requestedName);
                    }
                    dimensions.remove(lookup, requestedName);
                    diskDimensions.remove(lookup, requestedName);
                    diskWorlds.remove(lookup);
                    storage.logFailure(throwable);
                    return Result.of(Status.FAILED, requestedName);
                });
    }

    @NotNull
    public CompletableFuture<Result> createWorld(@NotNull final String requestedDimension,
                                                  @NotNull final String requestedWorld,
                                                  @NotNull final WorldTypeMode type) {
        final String dimension = dimensions.get(lower(requestedDimension));
        if (dimension == null) {
            return CompletableFuture.completedFuture(Result.of(Status.MISSING, requestedDimension));
        }
        if (settings.isBlocked(dimension, requestedWorld)) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, dimension + ':' + requestedWorld));
        }
        final String worldLookup = lower(requestedWorld);
        final ManagedWorld managed = new ManagedWorld(dimension, requestedWorld, type);
        synchronized (registryLock) {
            final String existing = worldCollision(dimension, worldLookup);
            if (existing != null) {
                return CompletableFuture.completedFuture(Result.of(Status.ALREADY_EXISTS, dimension + ':' + existing));
            }
            if (!operations.add(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(Status.FAILED, managed));
            }
        }

        if (scheduler.isFolia()) {
            registerWorld(managed);
            pendingInitializations.add(managed.lookupKey());
            startupDisabled.remove(managed.lookupKey());
            return scheduler.supplyAsync(() -> {
                        try {
                            dimensionPack.enable(managed);
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    })
                    .thenCompose(ignored -> saveSnapshot())
                    .handle((ignored, throwable) -> finishFoliaCreation(managed, throwable));
        }

        return scheduler.supplyGlobal(() -> createBukkitWorld(managed, true))
                .thenCompose(world -> {
                    if (world == null) {
                        return CompletableFuture.completedFuture(Result.of(Status.FAILED, managed));
                    }
                    return applyCreationDefaults(world, type).thenCompose(ignored -> {
                        registerWorld(managed);
                        runtimeLoaded.add(managed.lookupKey());
                        markUsage(managed.lookupKey());
                        return saveSnapshot().thenApply(_ -> Result.of(Status.SUCCESS, managed));
                    });
                })
                .exceptionally(throwable -> {
                    storage.logFailure(throwable);
                    return Result.of(Status.FAILED, managed);
                })
                .whenComplete((_, _) -> operations.remove(managed.lookupKey()));
    }

    @NotNull
    public CompletableFuture<Result> loadWorld(@NotNull final ManagedWorld managed) {
        if (settings.isBlocked(managed.dimension(), managed.name())) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, managed));
        }
        if (pendingWorldDeletions.contains(managed.lookupKey())) {
            return CompletableFuture.completedFuture(Result.of(Status.MISSING, managed));
        }
        if (scheduler.isFolia()) {
            final boolean alreadyLoaded = runtimeLoaded.contains(managed.lookupKey());
            if (!startupDisabled.contains(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(
                        alreadyLoaded ? Status.ALREADY_LOADED : Status.RESTART_REQUIRED, managed));
            }
            if (!operations.add(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(Status.FAILED, managed));
            }
            return enableForNextStartup(managed)
                    .thenApply(ignored -> Result.of(alreadyLoaded ? Status.ALREADY_LOADED : Status.RESTART_REQUIRED, managed))
                    .exceptionally(throwable -> {
                        storage.logFailure(throwable);
                        return Result.of(Status.FAILED, managed);
                    })
                    .whenComplete((_, _) -> operations.remove(managed.lookupKey()));
        }
        synchronized (registryLock) {
            if (worlds.get(managed.lookupKey()) != managed
                    || operations.contains("dimension:" + lower(managed.dimension()))
                    || !operations.add(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(Status.FAILED, managed));
            }
        }
        return storage.prepareLegacyWorld(worldPath(managed), DimensionPack.legacyWorldFolder(root, managed, false))
                .thenCompose(ignored -> scheduler.supplyGlobal(() -> loadPaperWorld(managed)))
                .exceptionally(throwable -> {
                    storage.logFailure(throwable);
                    return Result.of(Status.FAILED, managed);
                })
                .whenComplete((_, _) -> operations.remove(managed.lookupKey()));
    }

    @NotNull
    public CompletableFuture<Result> unloadWorld(@NotNull final ManagedWorld managed, final boolean automatic) {
        if (settings.isBlocked(managed.dimension(), managed.name())) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, managed));
        }
        if (scheduler.isFolia()) {
            if (startupDisabled.contains(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(
                        runtimeLoaded.contains(managed.lookupKey()) ? Status.RESTART_REQUIRED : Status.SUCCESS, managed));
            }
            if (!operations.add(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(Status.FAILED, managed));
            }
            if (automatic) {
                automaticallyDisabled.add(managed.lookupKey());
            }
            return disableForNextStartup(managed)
                    .thenCompose(ignored -> {
                        if (automatic && (hasPlayers(managed.lookupKey())
                                || automaticReenableRequested.remove(managed.lookupKey()))) {
                            return enableForNextStartup(managed)
                                    .thenApply(_ -> {
                                        automaticallyDisabled.remove(managed.lookupKey());
                                        return Result.of(Status.IN_USE, managed);
                                    });
                        }
                        return CompletableFuture.completedFuture(Result.of(
                                runtimeLoaded.contains(managed.lookupKey())
                                        ? Status.RESTART_REQUIRED : Status.SUCCESS, managed));
                    })
                    .exceptionally(throwable -> {
                        storage.logFailure(throwable);
                        return Result.of(Status.FAILED, managed);
                    })
                    .whenComplete((result, throwable) -> {
                        operations.remove(managed.lookupKey());
                        if (automatic && (throwable != null || result == null || result.status() == Status.FAILED)) {
                            automaticallyDisabled.remove(managed.lookupKey());
                            automaticReenableRequested.remove(managed.lookupKey());
                        }
                    });
        }
        return scheduler.supplyGlobal(() -> unloadPaperWorld(managed, automatic));
    }

    @NotNull
    public CompletableFuture<Result> unloadDimension(@NotNull final String requestedDimension) {
        final String dimension = dimensions.get(lower(requestedDimension));
        if (dimension == null) {
            return CompletableFuture.completedFuture(Result.of(Status.MISSING, requestedDimension));
        }
        final Optional<String> blocked = blockedTargetInDimension(dimension);
        if (blocked.isPresent()) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, blocked.get()));
        }
        final List<ManagedWorld> contained = worldsIn(dimension);
        if (scheduler.isFolia()) {
            final Set<String> previouslyDisabled = contained.stream().map(ManagedWorld::lookupKey)
                    .filter(startupDisabled::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
            return scheduler.supplyAsync(() -> {
                        try {
                            for (final ManagedWorld world : contained) {
                                if (!settings.isBlocked(world.dimension(), world.name())) {
                                    dimensionPack.disable(world);
                                }
                            }
                            contained.forEach(world -> startupDisabled.add(world.lookupKey()));
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    })
                    .thenCompose(ignored -> saveSnapshot())
                    .whenComplete((ignored, throwable) -> {
                        if (throwable != null) {
                            restoreStartupState(contained, previouslyDisabled);
                        }
                    })
                    .thenApply(ignored -> new Result(Status.RESTART_REQUIRED, dimension, null,
                            (int) contained.stream().filter(this::isLoaded).count()))
                    .exceptionally(throwable -> {
                        storage.logFailure(throwable);
                        return Result.of(Status.FAILED, dimension);
                    });
        }
        return scheduler.supplyGlobal(() -> unloadPaperDimension(dimension, contained));
    }

    @NotNull
    public CompletableFuture<Boolean> teleport(@NotNull final Player player, @NotNull final ManagedWorld managed) {
        return teleportLocation(managed).thenCompose(destination -> destination
                .map(location -> scheduler.supplyEntity(player, () -> player.teleportAsync(location))
                        .thenCompose(result -> result))
                .orElseGet(() -> CompletableFuture.completedFuture(false)));
    }

    public void playerEnteredWorld(@NotNull final Player player) {
        final ManagedWorld managed = byBukkitWorld(player.getWorld());
        if (managed == null) {
            return;
        }
        final String key = managed.lookupKey();
        runtimeLoaded.add(key);
        playersByWorld.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet()).add(player.getUniqueId());
        lastEmptySince.remove(key);
        if (scheduler.isFolia() && plugin.isOperational() && automaticallyDisabled.contains(key)) {
            if (!operations.add(key)) {
                automaticReenableRequested.add(key);
                return;
            }
            enableForNextStartup(managed).whenComplete((ignored, throwable) -> {
                operations.remove(key);
                if (throwable != null) {
                    storage.logFailure(throwable);
                } else {
                    automaticallyDisabled.remove(key);
                }
            });
        }
    }

    public void playerLeftWorld(@NotNull final UUID playerId, @NotNull final World world) {
        final ManagedWorld managed = byBukkitWorld(world);
        if (managed == null) {
            return;
        }
        final Set<UUID> players = playersByWorld.get(managed.lookupKey());
        if (players != null) {
            players.remove(playerId);
        }
        markUsage(managed.lookupKey());
    }

    public boolean isLoaded(@NotNull final ManagedWorld world) {
        return runtimeLoaded.contains(world.lookupKey());
    }

    @NotNull
    public List<String> visibleDimensions() {
        return dimensions.values().stream()
                .filter(dimension -> !settings.isBlocked(dimension, null))
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
    }

    @NotNull
    public List<ManagedWorld> visibleWorlds(@NotNull final String dimension) {
        return worlds.values().stream()
                .filter(world -> world.dimension().equalsIgnoreCase(dimension))
                .filter(world -> !settings.isBlocked(world.dimension(), world.name()))
                .sorted(Comparator.comparing(ManagedWorld::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    @NotNull
    public List<String> visibleWorldIds() {
        return worlds.values().stream()
                .filter(world -> !settings.isBlocked(world.dimension(), world.name()))
                .map(ManagedWorld::id)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
    }

    @NotNull
    public List<String> visibleDiskDimensions() {
        return diskDimensions.values().stream()
                .filter(dimension -> !settings.isBlocked(dimension, null))
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
    }

    @NotNull
    public CompletableFuture<Result> importDimension(@NotNull final String requestedDimension,
                                                     @NotNull final WorldTypeMode type) {
        if (settings.isBlocked(requestedDimension, null)) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, requestedDimension));
        }
        final String lookup = lower(requestedDimension);
        return storage.scan(root).thenCompose(disk -> {
            refreshDiskCache(disk);
            final String actualDimension = diskDimensions.get(lookup);
            if (actualDimension == null) {
                return CompletableFuture.completedFuture(Result.of(Status.MISSING, requestedDimension));
            }
            return storage.scanWorldNames(root.resolve(actualDimension), settings.requireLevelDat())
                    .thenCompose(names -> registerImportedWorlds(actualDimension, names, type));
        }).exceptionally(throwable -> {
            storage.logFailure(throwable);
            return Result.of(Status.FAILED, requestedDimension);
        });
    }

    @NotNull
    public CompletableFuture<Result> importLegacyWorld(@NotNull final String sourceName,
                                                        @NotNull final String requestedDimension,
                                                        @NotNull final String requestedWorld) {
        if (!validName(sourceName) || !validName(requestedDimension) || !validName(requestedWorld)) {
            return CompletableFuture.completedFuture(Result.of(Status.IMPORT_SOURCE_INVALID, sourceName));
        }
        final String dimensionKey = lower(requestedDimension);
        final ManagedWorld managed;
        synchronized (registryLock) {
            final String dimension = dimensionCollision(dimensionKey);
            if (dimension == null) {
                return CompletableFuture.completedFuture(Result.of(Status.MISSING, requestedDimension));
            }
            managed = new ManagedWorld(dimension, requestedWorld, WorldTypeMode.NORMAL);
            if (settings.isBlocked(dimension, requestedWorld)) {
                return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, managed));
            }
            if (worldCollision(dimension, lower(requestedWorld)) != null
                    || (dimensionKey.equals("minecraft") && BUILTIN_WORLD_NAMES.contains(lower(requestedWorld)))) {
                return CompletableFuture.completedFuture(Result.of(Status.ALREADY_EXISTS, managed));
            }
            if (importingLegacyWorld || pendingDimensionDeletions.contains(dimensionKey)
                    || pendingWorldDeletions.contains(managed.lookupKey())
                    || operations.contains("dimension:" + dimensionKey) || !operations.add(managed.lookupKey())) {
                return CompletableFuture.completedFuture(Result.of(Status.IN_USE, managed));
            }
            importingLegacyWorld = true;
        }

        final Path pluginDirectory = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        final Path source = pluginDirectory.resolve("imports").resolve(sourceName);
        final Path target = worldPath(managed);
        final boolean folia = scheduler.isFolia();
        return scheduler.supplyAsync(() -> {
                    try {
                        return root.equals(DimensionPack.levelDirectory(pluginDirectory).resolve("dimensions"));
                    } catch (final IOException exception) {
                        throw new CompletionException(exception);
                    }
                })
                .thenCompose(validRoot -> {
                    if (!validRoot) {
                        return CompletableFuture.completedFuture(Result.of(Status.IMPORT_ROOT_INVALID, managed));
                    }
                    return storage.copyLegacyWorld(source, target, DimensionPack.legacyWorldFolder(root, managed, folia))
                            .thenCompose(copy -> switch (copy) {
                                case COPIED -> finishLegacyImport(managed, target, folia);
                                case SOURCE_MISSING -> CompletableFuture.completedFuture(
                                        Result.of(Status.IMPORT_SOURCE_MISSING, sourceName));
                                case SOURCE_INVALID -> CompletableFuture.completedFuture(
                                        Result.of(Status.IMPORT_SOURCE_INVALID, sourceName));
                                case TARGET_EXISTS -> CompletableFuture.completedFuture(
                                        Result.of(Status.ALREADY_EXISTS, managed));
                            });
                })
                .exceptionally(throwable -> {
                    storage.logFailure(throwable);
                    return Result.of(Status.FAILED, managed);
                })
                .whenComplete((_, _) -> {
                    synchronized (registryLock) {
                        operations.remove(managed.lookupKey());
                        importingLegacyWorld = false;
                    }
                });
    }

    private CompletableFuture<Result> finishLegacyImport(final ManagedWorld managed, final Path target,
                                                          final boolean folia) {
        if (!plugin.isOperational() || settings.isBlocked(managed.dimension(), managed.name())) {
            return storage.deleteDirectory(root, target).thenApply(ignored -> Result.of(Status.BLOCKED, managed));
        }
        final String dimensionKey = lower(managed.dimension());
        final boolean addedDimension;
        synchronized (registryLock) {
            addedDimension = dimensions.putIfAbsent(dimensionKey, managed.dimension()) == null;
            registerWorld(managed);
        }
        return saveSnapshot().thenApply(ignored -> Result.of(folia ? Status.RESTART_REQUIRED : Status.SUCCESS, managed))
                .exceptionallyCompose(throwable -> {
                    synchronized (registryLock) {
                        unregisterWorld(managed);
                        if (addedDimension && worldsIn(managed.dimension()).isEmpty()) {
                            dimensions.remove(dimensionKey, managed.dimension());
                        }
                    }
                    storage.logFailure(throwable);
                    return storage.deleteDirectory(root, target).thenApply(ignored -> Result.of(Status.FAILED, managed));
                })
                .thenCompose(result -> {
                    if (result.status() != Status.SUCCESS) {
                        return CompletableFuture.completedFuture(result);
                    }
                    return storage.prepareLegacyWorld(target, DimensionPack.legacyWorldFolder(root, managed, false))
                            .thenCompose(ignored -> scheduler.supplyGlobal(() -> loadPaperWorld(managed)))
                            .thenApply(loaded -> loaded.status() == Status.FAILED
                                    ? Result.of(Status.IMPORT_LOAD_FAILED, managed) : loaded)
                            .exceptionally(throwable -> {
                                storage.logFailure(throwable);
                                return Result.of(Status.IMPORT_LOAD_FAILED, managed);
                            });
                });
    }

    @NotNull
    public CompletableFuture<Result> deleteWorld(@NotNull final ManagedWorld managed) {
        if (settings.isBlocked(managed.dimension(), managed.name())) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, managed));
        }
        if (!operations.add(managed.lookupKey())) {
            return CompletableFuture.completedFuture(Result.of(Status.FAILED, managed));
        }
        if (scheduler.isFolia()) {
            final boolean wasLoaded = runtimeLoaded.contains(managed.lookupKey());
            final boolean wasStartupDisabled = startupDisabled.contains(managed.lookupKey());
            final boolean wasPendingInitialization = pendingInitializations.contains(managed.lookupKey());
            unregisterWorld(managed);
            pendingWorldDeletions.add(managed.lookupKey());
            startupDisabled.remove(managed.lookupKey());
            pendingInitializations.remove(managed.lookupKey());
            return scheduler.supplyAsync(() -> {
                        try {
                            dimensionPack.disable(managed);
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    })
                    .thenCompose(ignored -> saveSnapshot())
                    .thenApply(ignored -> Result.of(Status.RESTART_REQUIRED, managed))
                    .exceptionally(throwable -> {
                        pendingWorldDeletions.remove(managed.lookupKey());
                        registerWorld(managed);
                        if (wasLoaded) {
                            runtimeLoaded.add(managed.lookupKey());
                        }
                        if (wasStartupDisabled) {
                            startupDisabled.add(managed.lookupKey());
                        } else {
                            startupDisabled.remove(managed.lookupKey());
                            try {
                                dimensionPack.enable(managed);
                            } catch (final IOException cleanupFailure) {
                                plugin.getLogger().log(Level.WARNING,
                                        "Could not restore the dimension definition for " + managed.id(), cleanupFailure);
                            }
                        }
                        if (wasPendingInitialization) {
                            pendingInitializations.add(managed.lookupKey());
                        }
                        storage.logFailure(throwable);
                        return Result.of(Status.FAILED, managed);
                    })
                    .whenComplete((_, _) -> operations.remove(managed.lookupKey()));
        }
        return evacuateAndUnload(List.of(managed), false).thenCompose(evacuated -> {
            if (!evacuated) {
                return CompletableFuture.completedFuture(Result.of(Status.IN_USE, managed));
            }
            return storage.deleteDirectory(root, worldPath(managed))
                    .thenCompose(ignored -> scheduler.supplyAsync(() -> {
                        try {
                            dimensionPack.delete(managed.dimension(), managed.name());
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    }))
                    .thenRun(() -> unregisterWorld(managed))
                    .thenCompose(ignored -> saveSnapshot())
                    .thenApply(ignored -> Result.of(Status.SUCCESS, managed));
        }).exceptionally(throwable -> {
            storage.logFailure(throwable);
            return Result.of(Status.FAILED, managed);
        }).whenComplete((_, _) -> operations.remove(managed.lookupKey()));
    }

    @NotNull
    public CompletableFuture<Result> deleteDimension(@NotNull final String requestedDimension) {
        final String dimension = dimensions.get(lower(requestedDimension));
        if (dimension == null) {
            return CompletableFuture.completedFuture(Result.of(Status.MISSING, requestedDimension));
        }
        final Optional<String> blocked = blockedTargetInDimension(dimension);
        if (blocked.isPresent()) {
            return CompletableFuture.completedFuture(Result.of(Status.BLOCKED, blocked.get()));
        }
        final String dimensionKey = lower(dimension);
        synchronized (registryLock) {
            if (operations.stream().anyMatch(key -> key.startsWith(dimensionKey + ':'))
                    || !operations.add("dimension:" + dimensionKey)) {
                return CompletableFuture.completedFuture(Result.of(Status.IN_USE, dimension));
            }
        }
        final List<ManagedWorld> contained = worldsIn(dimension);
        if (scheduler.isFolia()) {
            final Set<String> previouslyLoaded = contained.stream().map(ManagedWorld::lookupKey)
                    .filter(runtimeLoaded::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
            final Set<String> previouslyDisabled = contained.stream().map(ManagedWorld::lookupKey)
                    .filter(startupDisabled::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
            final Set<String> previouslyPending = contained.stream().map(ManagedWorld::lookupKey)
                    .filter(pendingInitializations::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
            contained.forEach(this::unregisterWorld);
            dimensions.remove(dimensionKey, dimension);
            diskDimensions.remove(dimensionKey);
            diskWorlds.remove(dimensionKey);
            pendingDimensionDeletions.add(dimensionKey);
            startupDisabled.removeIf(key -> key.startsWith(dimensionKey + ':'));
            pendingInitializations.removeIf(key -> key.startsWith(dimensionKey + ':'));
            return scheduler.supplyAsync(() -> {
                        try {
                            for (final ManagedWorld world : contained) {
                                dimensionPack.disable(world);
                            }
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    })
                    .thenCompose(ignored -> saveSnapshot())
                    .thenApply(ignored -> new Result(Status.RESTART_REQUIRED, dimension, null, contained.size()))
                    .exceptionally(throwable -> {
                        dimensions.put(dimensionKey, dimension);
                        diskDimensions.put(dimensionKey, dimension);
                        contained.forEach(this::registerWorld);
                        runtimeLoaded.addAll(previouslyLoaded);
                        startupDisabled.addAll(previouslyDisabled);
                        pendingInitializations.addAll(previouslyPending);
                        for (final ManagedWorld world : contained) {
                            if (!previouslyDisabled.contains(world.lookupKey())) {
                                try {
                                    dimensionPack.enable(world);
                                } catch (final IOException cleanupFailure) {
                                    plugin.getLogger().log(Level.WARNING,
                                            "Could not restore the dimension definition for " + world.id(), cleanupFailure);
                                }
                            }
                        }
                        pendingDimensionDeletions.remove(dimensionKey);
                        storage.logFailure(throwable);
                        return Result.of(Status.FAILED, dimension);
                    })
                    .whenComplete((_, _) -> operations.remove("dimension:" + dimensionKey));
        }
        return evacuateAndUnload(contained, false).thenCompose(evacuated -> {
            if (!evacuated) {
                return CompletableFuture.completedFuture(Result.of(Status.IN_USE, dimension));
            }
            return storage.deleteDirectory(root, dimensionPath(dimension))
                    .thenCompose(ignored -> scheduler.supplyAsync(() -> {
                        try {
                            dimensionPack.deleteDimension(dimension);
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    }))
                    .thenRun(() -> {
                        contained.forEach(this::unregisterWorld);
                        dimensions.remove(dimensionKey, dimension);
                        diskDimensions.remove(dimensionKey);
                        diskWorlds.remove(dimensionKey);
                    })
                    .thenCompose(ignored -> saveSnapshot())
                    .thenApply(ignored -> new Result(Status.SUCCESS, dimension, null, contained.size()));
        }).exceptionally(throwable -> {
            storage.logFailure(throwable);
            return Result.of(Status.FAILED, dimension);
        }).whenComplete((_, _) -> operations.remove("dimension:" + dimensionKey));
    }

    @NotNull
    public Optional<String> actualDimension(@NotNull final String requested) {
        return Optional.ofNullable(dimensions.get(lower(requested)));
    }

    @NotNull
    public CompletableFuture<Result> unloadAllLoadedWorlds() {
        final List<ManagedWorld> loaded = worlds.values().stream()
                .filter(this::isLoaded)
                .filter(world -> !settings.isBlocked(world.dimension(), world.name()))
                .sorted(Comparator.comparing(ManagedWorld::id, String.CASE_INSENSITIVE_ORDER))
                .toList();
        if (scheduler.isFolia()) {
            final Set<String> previouslyDisabled = loaded.stream().map(ManagedWorld::lookupKey)
                    .filter(startupDisabled::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
            return scheduler.supplyAsync(() -> {
                        try {
                            for (final ManagedWorld world : loaded) {
                                dimensionPack.disable(world);
                            }
                            loaded.forEach(world -> startupDisabled.add(world.lookupKey()));
                            return null;
                        } catch (final IOException exception) {
                            throw new CompletionException(exception);
                        }
                    })
                    .thenCompose(ignored -> saveSnapshot())
                    .whenComplete((ignored, throwable) -> {
                        if (throwable != null) {
                            restoreStartupState(loaded, previouslyDisabled);
                        }
                    })
                    .thenApply(ignored -> new Result(Status.RESTART_REQUIRED, "worldloader", null, loaded.size()))
                    .exceptionally(throwable -> {
                        storage.logFailure(throwable);
                        return Result.of(Status.FAILED, "worldloader");
                    });
        }
        return evacuateAndUnload(loaded, true).thenApply(success -> new Result(
                success ? Status.SUCCESS : Status.FAILED, "worldloader", null, success ? loaded.size() : 0));
    }

    private void loadRegistry(final WorldStorage.Snapshot snapshot, final WorldStorage.DiskSnapshot disk) {
        for (final String dimension : snapshot.dimensions()) {
            if (validName(dimension)) {
                dimensions.putIfAbsent(lower(dimension), dimension);
            }
        }
        for (final ManagedWorld world : snapshot.worlds()) {
            if (!validName(world.dimension()) || !validName(world.name())) {
                plugin.getLogger().warning("Ignored invalid storage entry: " + world.id());
                continue;
            }
            dimensions.putIfAbsent(lower(world.dimension()), world.dimension());
            registerWorld(world);
        }
        startupDisabled.addAll(snapshot.startupDisabledWorlds());
        pendingInitializations.addAll(snapshot.pendingInitializations());
        pendingWorldDeletions.addAll(snapshot.pendingWorldDeletions());
        pendingDimensionDeletions.addAll(snapshot.pendingDimensionDeletions());
        refreshDiskCache(disk);
    }

    private CompletableFuture<Void> discoverRuntimeState() {
        return scheduler.supplyGlobal(() -> {
            for (final World world : Bukkit.getWorlds()) {
                final ManagedWorld managed = byBukkitWorld(world);
                if (managed != null) {
                    runtimeLoaded.add(managed.lookupKey());
                }
            }
            return List.copyOf(Bukkit.getOnlinePlayers());
        }).thenCompose(players -> {
            final List<CompletableFuture<Void>> tracking = players.stream()
                    .map(player -> scheduler.<Void>supplyEntity(player, () -> {
                        playerEnteredWorld(player);
                        return null;
                    }))
                    .toList();
            return CompletableFuture.allOf(tracking.toArray(CompletableFuture[]::new));
        }).thenRun(() -> runtimeLoaded.forEach(this::markUsage));
    }

    private CompletableFuture<Void> initializeCreatedWorlds() {
        final List<CompletableFuture<Void>> initializations = new ArrayList<>();
        for (final String key : List.copyOf(pendingInitializations)) {
            final ManagedWorld managed = worlds.get(key);
            if (managed == null || !runtimeLoaded.contains(key)) {
                continue;
            }
            final CompletableFuture<Void> initialization = scheduler.supplyGlobal(() -> getBukkitWorld(managed))
                    .thenCompose(world -> world == null
                            ? CompletableFuture.completedFuture(null)
                            : applyCreationDefaults(world, managed.type()))
                    .thenRun(() -> pendingInitializations.remove(key));
            initializations.add(initialization);
        }
        if (initializations.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.allOf(initializations.toArray(CompletableFuture[]::new))
                .thenCompose(ignored -> saveSnapshot());
    }

    private CompletableFuture<Void> applyCreationDefaults(final World world, final WorldTypeMode type) {
        return scheduler.supplyGlobal(() -> {
            world.setGameRule(GameRules.RANDOM_TICK_SPEED, settings.randomTickSpeed());
            world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER,
                    settings.fireSpread() ? ENABLED_FIRE_SPREAD_RADIUS : 0);
            world.setGameRule(GameRules.SPAWN_MOBS, settings.mobSpawning());
            world.setGameRule(GameRules.ADVANCE_TIME, settings.daylightCycle());
            world.setGameRule(GameRules.ADVANCE_WEATHER, settings.weatherCycle());
            world.setStorm(false);
            world.setThundering(false);
            if (type != WorldTypeMode.AIR || !settings.airPlatformEnabled()) {
                return null;
            }
            final int y = Math.clamp(settings.airPlatformY(), world.getMinHeight() + 1, world.getMaxHeight() - 2);
            return new Location(world, 0.5D, y + 1.0D, 0.5D);
        }).thenCompose(platform -> {
            if (platform == null) {
                return CompletableFuture.completedFuture(null);
            }
            return scheduler.supplyRegion(platform, () -> world.getChunkAtAsync(platform)).thenCompose(value -> value)
                    .thenCompose(ignored -> scheduler.supplyRegion(platform, () -> {
                        Material material = Material.matchMaterial(settings.airPlatformMaterial());
                        if (material == null || !material.isBlock() || material.isAir()) {
                            material = Material.GLASS;
                        }
                        final int radius = settings.airPlatformRadius();
                        final int y = platform.getBlockY() - 1;
                        for (int x = -radius; x <= radius; x++) {
                            for (int z = -radius; z <= radius; z++) {
                                world.getBlockAt(x, y, z).setType(material, false);
                            }
                        }
                        return null;
                    }))
                    .thenCompose(ignored -> scheduler.supplyGlobal(() -> {
                        world.setSpawnLocation(0, platform.getBlockY(), 0);
                        return null;
                    }));
        });
    }

    private CompletableFuture<Optional<Location>> teleportLocation(final ManagedWorld managed) {
        return scheduler.supplyGlobal(() -> {
            final World world = getBukkitWorld(managed);
            return world == null ? null : world.getSpawnLocation();
        }).thenCompose(spawn -> {
            if (spawn == null) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            if (!settings.safeSpawn() || managed.type() == WorldTypeMode.AIR) {
                return CompletableFuture.completedFuture(Optional.of(center(spawn)));
            }
            return scheduler.supplyRegion(spawn, () -> spawn.getWorld().getChunkAtAsync(spawn)).thenCompose(value -> value)
                    .thenCompose(ignored -> scheduler.supplyRegion(spawn, () -> {
                        final World world = spawn.getWorld();
                        final int y = world.getHighestBlockYAt(spawn.getBlockX(), spawn.getBlockZ()) + 1;
                        return Optional.of(center(new Location(world, spawn.getX(), y, spawn.getZ(),
                                spawn.getYaw(), spawn.getPitch())));
                    }));
        });
    }

    private Location center(final Location source) {
        final Location location = source.clone();
        if (settings.centerOnBlock()) {
            location.setX(location.getBlockX() + 0.5D);
            location.setZ(location.getBlockZ() + 0.5D);
        }
        return location;
    }

    private Result finishFoliaCreation(final ManagedWorld managed, final Throwable throwable) {
        operations.remove(managed.lookupKey());
        if (throwable == null) {
            return Result.of(Status.RESTART_REQUIRED, managed);
        }
        unregisterWorld(managed);
        pendingInitializations.remove(managed.lookupKey());
        try {
            dimensionPack.delete(managed.dimension(), managed.name());
        } catch (final IOException cleanupFailure) {
            plugin.getLogger().log(Level.WARNING,
                    "Could not roll back the dimension definition for " + managed.id(), cleanupFailure);
        }
        storage.logFailure(throwable);
        return Result.of(Status.FAILED, managed);
    }

    private CompletableFuture<Void> enableForNextStartup(final ManagedWorld managed) {
        final boolean wasDisabled = startupDisabled.contains(managed.lookupKey());
        return scheduler.supplyAsync(() -> {
            try {
                dimensionPack.enable(managed);
                startupDisabled.remove(managed.lookupKey());
                return null;
            } catch (final IOException exception) {
                throw new CompletionException(exception);
            }
        }).thenCompose(ignored -> saveSnapshot()).whenComplete((ignored, throwable) -> {
            if (throwable == null || !wasDisabled) {
                return;
            }
            startupDisabled.add(managed.lookupKey());
            try {
                dimensionPack.disable(managed);
            } catch (final IOException rollbackFailure) {
                plugin.getLogger().log(Level.WARNING,
                        "Could not roll back the startup state for " + managed.id(), rollbackFailure);
            }
        });
    }

    private CompletableFuture<Void> disableForNextStartup(final ManagedWorld managed) {
        final boolean wasDisabled = startupDisabled.contains(managed.lookupKey());
        return scheduler.supplyAsync(() -> {
            try {
                dimensionPack.disable(managed);
                startupDisabled.add(managed.lookupKey());
                return null;
            } catch (final IOException exception) {
                throw new CompletionException(exception);
            }
        }).thenCompose(ignored -> saveSnapshot()).whenComplete((ignored, throwable) -> {
            if (throwable == null || wasDisabled) {
                return;
            }
            startupDisabled.remove(managed.lookupKey());
            try {
                dimensionPack.enable(managed);
            } catch (final IOException rollbackFailure) {
                plugin.getLogger().log(Level.WARNING,
                        "Could not roll back the startup state for " + managed.id(), rollbackFailure);
            }
        });
    }

    private Result loadPaperWorld(final ManagedWorld managed) {
        requireGlobalThread();
        final World existing = getBukkitWorld(managed);
        if (existing != null) {
            runtimeLoaded.add(managed.lookupKey());
            markUsage(managed.lookupKey());
            return Result.of(Status.ALREADY_LOADED, managed);
        }
        final World world = createBukkitWorld(managed, false);
        if (world == null) {
            return Result.of(Status.FAILED, managed);
        }
        runtimeLoaded.add(managed.lookupKey());
        markUsage(managed.lookupKey());
        return Result.of(Status.SUCCESS, managed);
    }

    private Result unloadPaperWorld(final ManagedWorld managed, final boolean automatic) {
        requireGlobalThread();
        final World world = getBukkitWorld(managed);
        if (world == null) {
            clearRuntimeState(managed.lookupKey());
            return Result.of(Status.SUCCESS, managed);
        }
        if (!world.getPlayers().isEmpty()) {
            return Result.of(Status.IN_USE, managed);
        }
        final boolean save = !automatic || settings.saveBeforeUnload();
        if (!Bukkit.unloadWorld(world, save)) {
            return Result.of(Status.FAILED, managed);
        }
        clearRuntimeState(managed.lookupKey());
        return Result.of(Status.SUCCESS, managed);
    }

    private Result unloadPaperDimension(final String dimension, final List<ManagedWorld> contained) {
        requireGlobalThread();
        for (final ManagedWorld managed : contained) {
            final World world = getBukkitWorld(managed);
            if (world != null && !world.getPlayers().isEmpty()) {
                return Result.of(Status.IN_USE, dimension);
            }
        }
        int unloaded = 0;
        for (final ManagedWorld managed : contained) {
            if (getBukkitWorld(managed) == null) {
                continue;
            }
            final Result result = unloadPaperWorld(managed, false);
            if (result.status() != Status.SUCCESS) {
                return new Result(Status.FAILED, dimension, null, unloaded);
            }
            unloaded++;
        }
        return new Result(Status.SUCCESS, dimension, null, unloaded);
    }

    private CompletableFuture<Boolean> evacuateAndUnload(final Collection<ManagedWorld> managedWorlds,
                                                          final boolean forceEvacuation) {
        return scheduler.supplyGlobal(() -> prepareEvacuation(managedWorlds, forceEvacuation))
                .thenCompose(plan -> {
                    if (plan == null) {
                        return CompletableFuture.completedFuture(false);
                    }
                    final List<CompletableFuture<Boolean>> teleports = plan.teleports().stream()
                            .map(teleport -> scheduler.supplyEntity(teleport.player(),
                                            () -> teleport.player().teleportAsync(teleport.destination()))
                                    .thenCompose(value -> value))
                            .toList();
                    return CompletableFuture.allOf(teleports.toArray(CompletableFuture[]::new))
                            .thenCompose(ignored -> scheduler.supplyGlobal(() -> {
                                if (teleports.stream().anyMatch(future -> !Boolean.TRUE.equals(future.join()))) {
                                    return false;
                                }
                                for (final ManagedWorld managed : managedWorlds) {
                                    final World world = getBukkitWorld(managed);
                                    if (world != null && (!world.getPlayers().isEmpty() || !Bukkit.unloadWorld(world, true))) {
                                        return false;
                                    }
                                    clearRuntimeState(managed.lookupKey());
                                }
                                return true;
                            }));
                });
    }

    private EvacuationPlan prepareEvacuation(final Collection<ManagedWorld> managedWorlds,
                                              final boolean forceEvacuation) {
        requireGlobalThread();
        final World primary = Bukkit.getWorlds().stream()
                .filter(world -> byBukkitWorld(world) == null)
                .findFirst()
                .orElse(null);
        final List<PlayerTeleport> teleports = new ArrayList<>();
        for (final ManagedWorld managed : managedWorlds) {
            final World world = getBukkitWorld(managed);
            if (world == null || world.getPlayers().isEmpty()) {
                continue;
            }
            if ((!forceEvacuation && !settings.evacuateBeforeDelete()) || primary == null || primary.equals(world)) {
                return null;
            }
            final Location fallback = primary.getSpawnLocation();
            for (final Player player : List.copyOf(world.getPlayers())) {
                teleports.add(new PlayerTeleport(player, fallback));
            }
        }
        return new EvacuationPlan(List.copyOf(teleports));
    }

    private CompletableFuture<Result> registerImportedWorlds(final String dimension, final List<String> names,
                                                             final WorldTypeMode type) {
        final List<ManagedWorld> imported = new ArrayList<>();
        synchronized (registryLock) {
            for (final String name : names) {
                if (!validName(name) || settings.isBlocked(dimension, name)
                        || operations.contains(ManagedWorld.lookupKey(dimension, name))) {
                    continue;
                }
                final ManagedWorld managed = new ManagedWorld(dimension, name, type);
                if (worlds.putIfAbsent(managed.lookupKey(), managed) == null) {
                    worldsByPaperKey.put(paperKey(managed), managed);
                    imported.add(managed);
                }
            }
            if (!imported.isEmpty()) {
                dimensions.putIfAbsent(lower(dimension), dimension);
            }
        }
        if (imported.isEmpty()) {
            return CompletableFuture.completedFuture(new Result(Status.EMPTY, dimension, null, 0));
        }
        final CompletableFuture<Void> definitions;
        if (scheduler.isFolia()) {
            definitions = scheduler.supplyAsync(() -> {
                try {
                    for (final ManagedWorld world : imported) {
                        dimensionPack.enable(world);
                        startupDisabled.remove(world.lookupKey());
                    }
                    return null;
                } catch (final IOException exception) {
                    throw new CompletionException(exception);
                }
            });
        } else {
            definitions = CompletableFuture.completedFuture(null);
        }
        return definitions.thenCompose(ignored -> saveSnapshot())
                .thenApply(ignored -> new Result(
                        scheduler.isFolia() ? Status.RESTART_REQUIRED : Status.SUCCESS,
                        dimension, null, imported.size()))
                .exceptionally(throwable -> {
                    if (scheduler.isFolia()) {
                        for (final ManagedWorld world : imported) {
                            try {
                                dimensionPack.delete(world.dimension(), world.name());
                            } catch (final IOException cleanupFailure) {
                                plugin.getLogger().log(Level.WARNING,
                                        "Could not roll back the imported definition for " + world.id(), cleanupFailure);
                            }
                        }
                    }
                    imported.forEach(this::unregisterWorld);
                    storage.logFailure(throwable);
                    return Result.of(Status.FAILED, dimension);
                });
    }

    private void unloadIdleWorlds() {
        if (!plugin.isOperational()) {
            return;
        }
        final long now = System.currentTimeMillis();
        for (final String key : List.copyOf(runtimeLoaded)) {
            final ManagedWorld managed = worlds.get(key);
            if (managed == null || operations.contains(key) || startupDisabled.contains(key)
                    || settings.isBlocked(managed.dimension(), managed.name())) {
                continue;
            }
            if (hasPlayers(key)) {
                lastEmptySince.remove(key);
                continue;
            }
            final long emptySince = lastEmptySince.computeIfAbsent(key, ignored -> now);
            if (now - emptySince < settings.idleMillis()) {
                continue;
            }
            unloadWorld(managed, true).thenAccept(result -> {
                if (result.status() == Status.SUCCESS) {
                    plugin.getLogger().info("Automatically unloaded idle world: " + managed.id());
                } else if (result.status() == Status.RESTART_REQUIRED) {
                    plugin.getLogger().info("Idle world will unload after the next Folia restart: " + managed.id());
                }
            });
        }
    }

    private void markUsage(final String key) {
        if (hasPlayers(key)) {
            lastEmptySince.remove(key);
        } else {
            lastEmptySince.putIfAbsent(key, System.currentTimeMillis());
        }
    }

    private boolean hasPlayers(final String key) {
        final Set<UUID> players = playersByWorld.get(key);
        return players != null && !players.isEmpty();
    }

    private World createBukkitWorld(final ManagedWorld managed, final boolean newWorld) {
        requireGlobalThread();
        try {
            final WorldCreator creator = WorldCreator.ofKey(paperKey(managed))
                    .environment(World.Environment.NORMAL)
                    .generateStructures(settings.generateStructures());
            switch (managed.type()) {
                case AIR -> creator.generator(VoidChunkGenerator.INSTANCE).generateStructures(false);
                case FLAT -> creator.type(WorldType.FLAT);
                case NORMAL -> creator.type(WorldType.NORMAL);
            }
            final World world = creator.createWorld();
            if (world != null && newWorld) {
                world.setAutoSave(true);
            }
            return world;
        } catch (final RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "World could not be loaded: " + managed.id(), exception);
            return null;
        }
    }

    private void registerWorld(final ManagedWorld managed) {
        worlds.put(managed.lookupKey(), managed);
        worldsByPaperKey.put(paperKey(managed), managed);
        diskWorlds.computeIfAbsent(lower(managed.dimension()), ignored -> new ConcurrentHashMap<>())
                .put(lower(managed.name()), managed.name());
    }

    private void unregisterWorld(final ManagedWorld managed) {
        worlds.remove(managed.lookupKey(), managed);
        worldsByPaperKey.remove(paperKey(managed), managed);
        final Map<String, String> diskNames = diskWorlds.get(lower(managed.dimension()));
        if (diskNames != null) {
            diskNames.remove(lower(managed.name()));
        }
        clearRuntimeState(managed.lookupKey());
    }

    private void clearRuntimeState(final String key) {
        runtimeLoaded.remove(key);
        lastEmptySince.remove(key);
        playersByWorld.remove(key);
        automaticallyDisabled.remove(key);
        automaticReenableRequested.remove(key);
    }

    private void restoreStartupState(final Collection<ManagedWorld> managedWorlds,
                                     final Set<String> previouslyDisabled) {
        for (final ManagedWorld world : managedWorlds) {
            try {
                if (previouslyDisabled.contains(world.lookupKey())) {
                    startupDisabled.add(world.lookupKey());
                    dimensionPack.disable(world);
                } else {
                    startupDisabled.remove(world.lookupKey());
                    dimensionPack.enable(world);
                }
            } catch (final IOException rollbackFailure) {
                plugin.getLogger().log(Level.WARNING,
                        "Could not roll back the startup state for " + world.id(), rollbackFailure);
            }
        }
    }

    private void refreshDiskCache(final WorldStorage.DiskSnapshot disk) {
        diskDimensions.clear();
        diskDimensions.putAll(disk.dimensions());
        diskWorlds.clear();
        disk.worlds().forEach((dimension, names) -> diskWorlds.put(dimension, new ConcurrentHashMap<>(names)));
    }

    private List<ManagedWorld> worldsIn(final String dimension) {
        return worlds.values().stream()
                .filter(world -> world.dimension().equalsIgnoreCase(dimension))
                .toList();
    }

    private ManagedWorld byBukkitWorld(final World world) {
        return worldsByPaperKey.get(world.getKey());
    }

    private World getBukkitWorld(final ManagedWorld managed) {
        return Bukkit.getWorld(paperKey(managed));
    }

    private Path worldPath(final ManagedWorld managed) {
        return dimensionPath(managed.dimension()).resolve(lower(managed.name())).normalize();
    }

    private Path dimensionPath(final String dimension) {
        return root.resolve(lower(dimension)).normalize();
    }

    private NamespacedKey paperKey(final ManagedWorld managed) {
        return new NamespacedKey(lower(managed.dimension()), lower(managed.name()));
    }

    private String dimensionCollision(final String lookup) {
        final String registered = dimensions.get(lookup);
        return registered != null ? registered : diskDimensions.get(lookup);
    }

    private String worldCollision(final String dimension, final String lookup) {
        final ManagedWorld registered = worlds.get(ManagedWorld.lookupKey(dimension, lookup));
        if (registered != null) {
            return registered.name();
        }
        final Map<String, String> names = diskWorlds.get(lower(dimension));
        return names == null ? null : names.get(lookup);
    }

    private CompletableFuture<Void> saveSnapshot() {
        return storage.save(snapshot());
    }

    private WorldStorage.Snapshot snapshot() {
        return new WorldStorage.Snapshot(Set.copyOf(dimensions.values()), List.copyOf(worlds.values()),
                Set.copyOf(startupDisabled), Set.copyOf(pendingInitializations),
                Set.copyOf(pendingWorldDeletions), Set.copyOf(pendingDimensionDeletions));
    }

    private void requireGlobalThread() {
        if (!scheduler.isGlobalThread()) {
            throw new IllegalStateException("Global Bukkit operation attempted outside the platform global thread");
        }
    }

    private static String lower(final String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private record InitializationData(WorldStorage.Snapshot snapshot, WorldStorage.DiskSnapshot disk) {
    }

    private record PlayerTeleport(Player player, Location destination) {
    }

    private record EvacuationPlan(List<PlayerTeleport> teleports) {
    }
}
