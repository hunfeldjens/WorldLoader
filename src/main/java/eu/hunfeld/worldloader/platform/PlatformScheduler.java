package eu.hunfeld.worldloader.platform;

import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.key.Key;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

public final class PlatformScheduler {

    private static final Key FOLIA_BRAND = Key.key("papermc", "folia");

    private final Plugin plugin;
    private final Server server;
    private final boolean folia;

    public PlatformScheduler(@NotNull final Plugin plugin) {
        this.plugin = plugin;
        this.server = plugin.getServer();
        this.folia = ServerBuildInfo.buildInfo().isBrandCompatible(FOLIA_BRAND);
    }

    public boolean isFolia() {
        return folia;
    }

    public boolean isGlobalThread() {
        return folia ? server.isGlobalTickThread() : server.isPrimaryThread();
    }

    public void executeGlobal(@NotNull final Runnable action) {
        if (isGlobalThread()) {
            action.run();
        } else if (folia) {
            server.getGlobalRegionScheduler().execute(plugin, action);
        } else {
            server.getScheduler().runTask(plugin, action);
        }
    }

    public void executeEntity(@NotNull final Entity entity, @NotNull final Runnable action) {
        if (!folia) {
            executeGlobal(action);
            return;
        }
        if (server.isOwnedByCurrentRegion(entity)) {
            action.run();
            return;
        }
        entity.getScheduler().execute(plugin, action, null, 1L);
    }

    @NotNull
    public <T> CompletableFuture<T> supplyEntity(@NotNull final Entity entity, @NotNull final Supplier<T> action) {
        final CompletableFuture<T> future = new CompletableFuture<>();
        if (!folia) {
            executeGlobal(() -> complete(future, action));
            return future;
        }
        if (server.isOwnedByCurrentRegion(entity)) {
            complete(future, action);
            return future;
        }
        final boolean scheduled = entity.getScheduler().execute(plugin, () -> complete(future, action),
                () -> future.completeExceptionally(new IllegalStateException("Entity is no longer available")), 1L);
        if (!scheduled) {
            future.completeExceptionally(new IllegalStateException("Entity scheduler is retired"));
        }
        return future;
    }

    public void executeSender(@NotNull final CommandSender sender, @NotNull final Runnable action) {
        if (sender instanceof Entity entity) {
            executeEntity(entity, action);
        } else {
            executeGlobal(action);
        }
    }

    public void executeRegion(@NotNull final Location location, @NotNull final Runnable action) {
        if (!folia) {
            executeGlobal(action);
            return;
        }
        if (server.isOwnedByCurrentRegion(location)) {
            action.run();
        } else {
            server.getRegionScheduler().execute(plugin, location, action);
        }
    }

    @NotNull
    public <T> CompletableFuture<T> supplyRegion(@NotNull final Location location, @NotNull final Supplier<T> action) {
        final CompletableFuture<T> future = new CompletableFuture<>();
        executeRegion(location, () -> complete(future, action));
        return future;
    }

    @NotNull
    public <T> CompletableFuture<T> supplyGlobal(@NotNull final Supplier<T> action) {
        final CompletableFuture<T> future = new CompletableFuture<>();
        executeGlobal(() -> complete(future, action));
        return future;
    }

    @NotNull
    public <T> CompletableFuture<T> supplyAsync(@NotNull final Supplier<T> action) {
        final CompletableFuture<T> future = new CompletableFuture<>();
        if (folia) {
            server.getAsyncScheduler().runNow(plugin, ignored -> complete(future, action));
        } else {
            server.getScheduler().runTaskAsynchronously(plugin, () -> complete(future, action));
        }
        return future;
    }

    @NotNull
    public TaskHandle runGlobalAtFixedRate(@NotNull final Runnable action,
                                           final long initialDelayTicks, final long periodTicks) {
        if (folia) {
            final ScheduledTask task = server.getGlobalRegionScheduler().runAtFixedRate(
                    plugin, ignored -> action.run(), initialDelayTicks, periodTicks);
            return task::cancel;
        }
        final BukkitTask task = server.getScheduler().runTaskTimer(plugin, action, initialDelayTicks, periodTicks);
        return task::cancel;
    }

    public void cancelAll() {
        if (folia) {
            server.getGlobalRegionScheduler().cancelTasks(plugin);
            server.getAsyncScheduler().cancelTasks(plugin);
        } else {
            server.getScheduler().cancelTasks(plugin);
        }
    }

    private static <T> void complete(final CompletableFuture<T> future, final Supplier<T> action) {
        try {
            future.complete(action.get());
        } catch (final Throwable throwable) {
            future.completeExceptionally(throwable);
        }
    }

    @FunctionalInterface
    public interface TaskHandle {
        void cancel();
    }
}
