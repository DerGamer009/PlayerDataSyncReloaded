package de.craftingstudiopro.playerDataSyncReloaded.plugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.TimeUnit;

/**
 * Scheduling through Paper's region-aware schedulers, so the same code runs on Paper and Folia.
 * On Paper the global and entity schedulers run on the main thread, on Folia on the thread that owns
 * the region or the player. Anything that reads or changes a player runs on {@link #player}.
 */
public final class Tasks {
    private static final boolean FOLIA = classExists("io.papermc.paper.threadedregions.RegionizedServer");

    private final Plugin plugin;

    public Tasks(Plugin plugin) {
        this.plugin = plugin;
    }

    public static boolean isFolia() {
        return FOLIA;
    }

    /** Runs on the global region (Paper: main thread). For work not tied to a player or a place. */
    public void global(Runnable task) {
        Bukkit.getGlobalRegionScheduler().execute(plugin, task);
    }

    /**
     * Runs on the thread that owns the player. If the player is no longer on the server, or leaves
     * before the task runs, {@code retired} runs instead (on the global region); it may be null.
     */
    public void player(Player player, Runnable task, Runnable retired) {
        Runnable fallback = retired == null ? null : () -> global(retired);
        ScheduledTask scheduled = player.getScheduler().run(plugin, t -> task.run(), fallback);
        if (scheduled == null && retired != null) {
            global(retired);
        }
    }

    public void player(Player player, Runnable task) {
        player(player, task, null);
    }

    /** Runs off the server threads. */
    public void async(Runnable task) {
        Bukkit.getAsyncScheduler().runNow(plugin, t -> task.run());
    }

    /** Runs off the server threads after {@code delayTicks} (1 tick = 50 ms). */
    public void asyncLater(Runnable task, long delayTicks) {
        Bukkit.getAsyncScheduler().runDelayed(plugin, t -> task.run(), Math.max(1L, delayTicks) * 50L, TimeUnit.MILLISECONDS);
    }

    /** Repeats off the server threads every {@code periodTicks}, first after one period. */
    public ScheduledTask asyncTimer(Runnable task, long periodTicks) {
        long period = Math.max(1L, periodTicks) * 50L;
        return Bukkit.getAsyncScheduler().runAtFixedRate(plugin, t -> task.run(), period, period, TimeUnit.MILLISECONDS);
    }

    /** Cancels every task this plugin scheduled through the Paper schedulers. */
    public void cancelAll() {
        Bukkit.getGlobalRegionScheduler().cancelTasks(plugin);
        Bukkit.getAsyncScheduler().cancelTasks(plugin);
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
