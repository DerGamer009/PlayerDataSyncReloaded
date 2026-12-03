package de.craftingstudiopro.playerDataSyncReloaded.common;

import de.craftingstudiopro.playerDataSyncReloaded.api.PDSPlayer;

import java.util.UUID;
import java.util.logging.Logger;

public interface Platform {
    Logger getLogger();
    void runTask(Runnable task);
    void runTaskAsync(Runnable task);

    /**
     * Runs work that reads or changes this player on the thread that owns them (on Folia the
     * player's region thread). Runs on the main thread when the player is not online. The task must
     * look the player up again: they may have left in between.
     */
    default void runForPlayer(UUID uuid, Runnable task) {
        runTask(task);
    }
    boolean isOnline(UUID uuid);

    /**
     * Resolves an online player, or {@code null} if they are not on this server.
     * Needed by the Redis listener, which only receives a UUID.
     */
    PDSPlayer getPlayer(UUID uuid);

    void sendMessage(UUID uuid, String message);
    String getConfigString(String path, String def);
    boolean getConfigBoolean(String path, boolean def);
    java.util.List<String> getConfigStringList(String path);

    /** Name stored in saved records when {@code server_name} is not set. */
    default String getDefaultServerName() {
        return "unnamed";
    }
}
