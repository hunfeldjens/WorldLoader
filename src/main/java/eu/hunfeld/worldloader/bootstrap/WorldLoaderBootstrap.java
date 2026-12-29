package eu.hunfeld.worldloader.bootstrap;

import eu.hunfeld.worldloader.model.ManagedWorld;
import eu.hunfeld.worldloader.storage.WorldStorage;
import eu.hunfeld.worldloader.world.DimensionPack;
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import net.kyori.adventure.key.Key;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

// Paper loads this bootstrapper through the entry in paper-plugin.yml.
@SuppressWarnings({"unused", "UnstableApiUsage"})
public final class WorldLoaderBootstrap implements PluginBootstrap {

    private static final Key FOLIA_BRAND = Key.key("papermc", "folia");
    private static final String DEFAULT_WORLD_ROOT = "world/dimensions";
    private static final String DEFAULT_STORAGE_FILE = "storage.json";
    private static final Set<String> DEFAULT_BLOCKED_DIMENSIONS = Set.of("minecraft", "projekt", "privat");

    @Override
    public void bootstrap(final BootstrapContext context) {
        final Path dataDirectory = context.getDataDirectory().toAbsolutePath().normalize();
        try {
            final BootstrapSettings settings = loadSettings(dataDirectory);
            final Path serverDirectory = dataDirectory.getParent().getParent();
            final Path worldRoot = serverDirectory.resolve(settings.worldRoot()).normalize();
            if (worldRoot.equals(serverDirectory) || !worldRoot.startsWith(serverDirectory)) {
                throw new IllegalStateException("storage.world-root must be a child of the server directory");
            }
            final Path storageFile = dataDirectory.resolve(settings.storageFile()).normalize();
            if (!storageFile.getParent().equals(dataDirectory)) {
                throw new IllegalStateException("storage.file must not contain a directory path");
            }

            final DimensionPack pack = new DimensionPack(DimensionPack.activeRoot(dataDirectory));
            pack.ensureStructure();
            WorldStorage.Snapshot snapshot = WorldStorage.readBlocking(storageFile);
            snapshot = processPendingDeletions(snapshot, settings, worldRoot, pack);

            final boolean folia = ServerBuildInfo.buildInfo().isBrandCompatible(FOLIA_BRAND);
            for (final ManagedWorld world : snapshot.worlds()) {
                if (settings.isBlocked(world.dimension(), world.name())) {
                    continue;
                }
                if (folia && settings.operational()
                        && !snapshot.startupDisabledWorlds().contains(world.lookupKey())) {
                    final Path target = worldRoot.resolve(lower(world.dimension())).resolve(lower(world.name()));
                    try {
                        WorldStorage.prepareLegacyWorldBlocking(target,
                                DimensionPack.legacyWorldFolder(worldRoot, world, true));
                    } catch (final IOException | RuntimeException exception) {
                        context.getLogger().error("Could not prepare the legacy import of " + world.id(), exception);
                        pack.disable(world);
                        continue;
                    }
                    pack.enable(world);
                } else {
                    pack.disable(world);
                }
            }
            WorldStorage.writeBlocking(storageFile, snapshot);
        } catch (final IOException | RuntimeException exception) {
            throw new IllegalStateException("WorldLoader could not prepare its dimensions before world loading", exception);
        }
    }

    private static WorldStorage.Snapshot processPendingDeletions(
            final WorldStorage.Snapshot source, final BootstrapSettings settings,
            final Path worldRoot, final DimensionPack pack) throws IOException {
        final Set<String> dimensions = new HashSet<>(source.dimensions());
        final List<ManagedWorld> worlds = new ArrayList<>(source.worlds());
        final Set<String> startupDisabled = new HashSet<>(source.startupDisabledWorlds());
        final Set<String> pendingInitializations = new HashSet<>(source.pendingInitializations());
        final Set<String> pendingWorldDeletions = new HashSet<>(source.pendingWorldDeletions());
        final Set<String> pendingDimensionDeletions = new HashSet<>(source.pendingDimensionDeletions());

        for (final String requestedDimension : source.pendingDimensionDeletions()) {
            if (settings.isBlocked(requestedDimension, null)) {
                continue;
            }
            final String dimension = lower(requestedDimension);
            WorldStorage.deleteDirectoryBlocking(worldRoot, worldRoot.resolve(dimension));
            pack.deleteDimension(dimension);
            dimensions.removeIf(value -> value.equalsIgnoreCase(dimension));
            worlds.removeIf(world -> world.dimension().equalsIgnoreCase(dimension));
            startupDisabled.removeIf(key -> key.startsWith(dimension + ':'));
            pendingInitializations.removeIf(key -> key.startsWith(dimension + ':'));
            pendingWorldDeletions.removeIf(key -> key.startsWith(dimension + ':'));
            pendingDimensionDeletions.remove(requestedDimension);
        }

        for (final String requestedWorld : source.pendingWorldDeletions()) {
            final String[] id = splitId(requestedWorld);
            if (id == null || settings.isBlocked(id[0], id[1])) {
                continue;
            }
            WorldStorage.deleteDirectoryBlocking(worldRoot, worldRoot.resolve(id[0]).resolve(id[1]));
            pack.delete(id[0], id[1]);
            worlds.removeIf(world -> world.lookupKey().equals(id[0] + ':' + id[1]));
            startupDisabled.remove(id[0] + ':' + id[1]);
            pendingInitializations.remove(id[0] + ':' + id[1]);
            pendingWorldDeletions.remove(requestedWorld);
        }

        return new WorldStorage.Snapshot(dimensions, worlds, startupDisabled, pendingInitializations,
                pendingWorldDeletions, pendingDimensionDeletions);
    }

    private static BootstrapSettings loadSettings(final Path dataDirectory) throws IOException {
        final Path configFile = dataDirectory.resolve("config.yml");
        if (Files.notExists(configFile)) {
            return new BootstrapSettings(DEFAULT_WORLD_ROOT, DEFAULT_STORAGE_FILE, true,
                    DEFAULT_BLOCKED_DIMENSIONS, Set.of());
        }
        if (Files.isSymbolicLink(configFile)) {
            throw new IOException("Symbolic config.yml files are not supported");
        }
        final YamlConfiguration config = new YamlConfiguration();
        try {
            config.load(configFile.toFile());
        } catch (final InvalidConfigurationException exception) {
            throw new IOException("config.yml could not be read", exception);
        }
        return new BootstrapSettings(
                config.getString("storage.world-root", DEFAULT_WORLD_ROOT),
                config.getString("storage.file", DEFAULT_STORAGE_FILE),
                config.getBoolean("plugin-state.enabled", true),
                configuredSet(config, "blacklist.dimensions", DEFAULT_BLOCKED_DIMENSIONS),
                configuredSet(config, "blacklist.worlds", Set.of()));
    }

    private static Set<String> configuredSet(final YamlConfiguration config, final String path,
                                             final Set<String> defaults) {
        final List<String> values = config.contains(path)
                ? config.getStringList(path) : List.copyOf(defaults);
        final Set<String> result = new HashSet<>();
        values.forEach(value -> result.add(lower(value)));
        return Set.copyOf(result);
    }

    private static String[] splitId(final String value) {
        final String normalized = lower(value);
        final int separator = normalized.indexOf(':');
        if (separator <= 0 || separator != normalized.lastIndexOf(':') || separator == normalized.length() - 1) {
            return null;
        }
        return new String[]{normalized.substring(0, separator), normalized.substring(separator + 1)};
    }

    private static String lower(final String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private record BootstrapSettings(String worldRoot, String storageFile, boolean operational,
                                     Set<String> blockedDimensions, Set<String> blockedWorlds) {

        private boolean isBlocked(final String dimension, final String world) {
            final String lowerDimension = lower(dimension);
            if (blockedDimensions.contains(lowerDimension)) {
                return true;
            }
            if (world == null) {
                return false;
            }
            final String lowerWorld = lower(world);
            return blockedWorlds.contains(lowerWorld)
                    || blockedWorlds.contains(lowerDimension + ':' + lowerWorld);
        }
    }
}
