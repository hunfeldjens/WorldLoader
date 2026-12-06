package eu.hunfeld.worldloader;

import eu.hunfeld.worldloader.command.WorldLoaderCommand;
import eu.hunfeld.worldloader.config.PluginSettings;
import eu.hunfeld.worldloader.listener.WorldUsageListener;
import eu.hunfeld.worldloader.message.Messages;
import eu.hunfeld.worldloader.platform.PlatformScheduler;
import eu.hunfeld.worldloader.storage.WorldStorage;
import eu.hunfeld.worldloader.world.WorldManager;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class WorldLoader extends JavaPlugin {

    private final Object configurationWriteLock = new Object();
    private final ExecutorService configurationExecutor = Executors.newSingleThreadExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "WorldLoader-Config");
        thread.setDaemon(true);
        return thread;
    });
    private CompletableFuture<Void> pendingConfigurationWrite = CompletableFuture.completedFuture(null);

    private volatile PluginSettings settings;
    private volatile Messages messages;
    private WorldManager worldManager;
    private PlatformScheduler scheduler;
    private volatile boolean operational;

    @Override
    public void onEnable() {
        scheduler = new PlatformScheduler(this);
        saveDefaultConfig();
        final File languageFile = new File(getDataFolder(), "language.yml");
        if (!languageFile.isFile()) {
            saveResource("language.yml", false);
        }
        settings = PluginSettings.load(getConfig(), getLogger());
        messages = new Messages(getConfig(), loadLanguage());
        operational = getConfig().getBoolean("plugin-state.enabled", true);

        final Path worldContainer = getServer().getWorldContainer().toPath().toAbsolutePath().normalize();
        final Path root = worldContainer.resolve(settings.worldRoot()).normalize();
        if (root.equals(worldContainer) || !root.startsWith(worldContainer)) {
            getLogger().severe("storage.world-root must be a child of the server world container: " + worldContainer);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final Path dataDirectory = getDataFolder().toPath().toAbsolutePath().normalize();
        final Path storageFile = dataDirectory.resolve(settings.storageFile()).normalize();
        if (!storageFile.getParent().equals(dataDirectory)) {
            getLogger().severe("storage.file must not contain a directory path.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final WorldStorage storage = new WorldStorage(storageFile, getLogger());
        worldManager = new WorldManager(this, storage, scheduler, settings, root);

        final WorldLoaderCommand command = new WorldLoaderCommand(this, worldManager, scheduler);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register("worldloader", "Manages dimensions and worlds.",
                        java.util.List.of("wloader", "wl"), command));
        getServer().getPluginManager().registerEvents(new WorldUsageListener(worldManager), this);

        worldManager.initialize().whenComplete((ignored, throwable) -> {
            if (throwable != null) {
                getLogger().log(Level.SEVERE, "WorldLoader could not be initialized", throwable);
                if (isEnabled()) {
                    scheduler.executeGlobal(() -> getServer().getPluginManager().disablePlugin(this));
                }
                return;
            }
            if (!isEnabled()) {
                return;
            }
            scheduler.executeGlobal(() -> {
                if (isEnabled()) {
                    if (operational) {
                        worldManager.startIdleTask();
                    }
                    getLogger().info("WorldLoader " + getPluginMeta().getVersion()
                            + " is ready and " + (operational ? "enabled" : "disabled")
                            + " on " + (scheduler.isFolia() ? "Folia" : "Paper")
                            + ". World directory: " + worldManager.root());
                }
            });
        });
    }

    @Override
    public void onDisable() {
        HandlerList.unregisterAll(this);
        if (scheduler != null) {
            scheduler.cancelAll();
        }
        if (worldManager != null) {
            worldManager.stop();
        }
        configurationExecutor.shutdown();
        try {
            if (!configurationExecutor.awaitTermination(2L, TimeUnit.SECONDS)) {
                configurationExecutor.shutdownNow();
            }
        } catch (final InterruptedException exception) {
            configurationExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @NotNull
    public PluginSettings settings() {
        return settings;
    }

    @NotNull
    public Messages messages() {
        return messages;
    }

    public boolean isOperational() {
        return operational;
    }

    @NotNull
    public CompletableFuture<Boolean> changeOperationalState(final boolean enabled) {
        return scheduler.supplyGlobal(() -> {
            final boolean previous = operational;
            applyOperationalState(enabled);
            getConfig().set("plugin-state.enabled", enabled);
            return new StateWrite(previous, getConfig().saveToString());
        }).thenCompose(write -> queueConfigurationWrite(write.content())
                .handle((ignored, throwable) -> new StateWriteResult(write.previous(), throwable)))
                .thenCompose(result -> scheduler.supplyGlobal(() -> {
                    if (result.failure() == null) {
                        return true;
                    }
                    getLogger().log(Level.SEVERE, "The WorldLoader state could not be saved to config.yml", result.failure());
                    getConfig().set("plugin-state.enabled", result.previous());
                    applyOperationalState(result.previous());
                    return false;
                }));
    }

    @NotNull
    public CompletableFuture<Boolean> reloadPluginSettings() {
        return scheduler.supplyGlobal(() -> {
            final String previousRoot = settings.worldRoot();
            final String previousStorageFile = settings.storageFile();
            reloadConfig();
            settings = PluginSettings.load(getConfig(), getLogger());
            messages = new Messages(getConfig(), loadLanguage());
            worldManager.updateSettings(settings);
            getConfig().set("plugin-state.enabled", operational);
            if (operational) {
                worldManager.startIdleTask();
            } else {
                worldManager.stopIdleTask();
            }
            return previousRoot.equals(settings.worldRoot()) && previousStorageFile.equals(settings.storageFile());
        });
    }

    private void applyOperationalState(final boolean enabled) {
        operational = enabled;
        if (worldManager == null) {
            return;
        }
        if (enabled) {
            worldManager.startIdleTask();
        } else {
            worldManager.stopIdleTask();
        }
    }

    @NotNull
    private CompletableFuture<Void> queueConfigurationWrite(@NotNull final String content) {
        synchronized (configurationWriteLock) {
            pendingConfigurationWrite = pendingConfigurationWrite.exceptionally(ignored -> null)
                    .thenRunAsync(() -> writeConfiguration(content), configurationExecutor);
            return pendingConfigurationWrite;
        }
    }

    private void writeConfiguration(@NotNull final String content) {
        final Path file = getDataFolder().toPath().resolve("config.yml");
        final Path temporary = file.resolveSibling("config.yml.tmp");
        try {
            Files.createDirectories(file.getParent());
            if (Files.isSymbolicLink(file) || Files.isSymbolicLink(temporary)) {
                throw new IOException("Symbolic configuration files are not supported: " + file);
            }
            Files.writeString(temporary, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final java.nio.file.AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException exception) {
            throw new CompletionException(exception);
        }
    }

    @NotNull
    private YamlConfiguration loadLanguage() {
        final YamlConfiguration language = YamlConfiguration.loadConfiguration(new File(getDataFolder(), "language.yml"));
        final InputStream resource = getResource("language.yml");
        if (resource == null) {
            getLogger().severe("Bundled language.yml is missing from the plugin JAR.");
            return language;
        }
        try (InputStreamReader reader = new InputStreamReader(resource, StandardCharsets.UTF_8)) {
            language.setDefaults(YamlConfiguration.loadConfiguration(reader));
        } catch (final RuntimeException | java.io.IOException exception) {
            getLogger().log(Level.WARNING, "Bundled language defaults could not be loaded", exception);
        }
        return language;
    }

    private record StateWrite(boolean previous, String content) {
    }

    private record StateWriteResult(boolean previous, Throwable failure) {
    }
}
