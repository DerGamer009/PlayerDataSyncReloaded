package de.craftingstudiopro.playerDataSyncReloaded;

import de.craftingstudiopro.playerDataSyncReloaded.api.PlayerDataSyncAPI;
import de.craftingstudiopro.playerDataSyncReloaded.api.VersionHandler;
import de.craftingstudiopro.playerDataSyncReloaded.common.Migrator;
import de.craftingstudiopro.playerDataSyncReloaded.common.SyncManager;
import de.craftingstudiopro.playerDataSyncReloaded.common.storage.MongoStorage;
import de.craftingstudiopro.playerDataSyncReloaded.common.storage.SqlStorage;
import de.craftingstudiopro.playerDataSyncReloaded.common.storage.Storage;
import de.craftingstudiopro.playerDataSyncReloaded.plugin.api.BukkitPlayerDataSyncAPI;
// import de.craftingstudiopro.playerDataSyncReloaded.v26_1.VersionHandlerImpl;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import dev.faststats.bukkit.BukkitMetrics;
import dev.faststats.core.Metrics;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;


public final class PlayerDataSyncReloaded extends JavaPlugin implements Listener {

    private VersionHandler versionHandler;
    private Storage storage;
    private SyncManager syncManager;
    private de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPlatform platform;
    private de.craftingstudiopro.playerDataSyncReloaded.common.redis.RedisManager redisManager;
    private net.milkbowl.vault.economy.Economy economy;
    private de.craftingstudiopro.playerDataSyncReloaded.common.util.DiscordWebhookManager discordManager;
    private de.craftingstudiopro.playerDataSyncReloaded.common.BackupManager backupManager;
    private PlayerDataSyncAPI api;
    private ScheduledTask autoSaveTask;
    private final de.craftingstudiopro.playerDataSyncReloaded.plugin.Tasks tasks =
            new de.craftingstudiopro.playerDataSyncReloaded.plugin.Tasks(this);
    private final Metrics metrics = BukkitMetrics.factory()
            .token("744d645fca7c2275b2986db7cd58da0c")
            .create(this);


    @Override
    public void onEnable() {
        sendBanner();
        saveDefaultConfig();

        if (!setupVersionHandler()) {
            getLogger().severe("§cCould not support your server version: " + Bukkit.getBukkitVersion());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        debug("Version handler " + versionHandler.getClass().getSimpleName() + " initialized.");

        if (!setupStorage()) {
            getLogger().severe("§cFailed to initialize storage. Disabling plugin.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        getLogger().info("§aSuccessfully connected to storage backend.");

        this.platform = new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPlatform(this);
        this.syncManager = new SyncManager(platform, storage, versionHandler);
        this.backupManager = new de.craftingstudiopro.playerDataSyncReloaded.common.BackupManager(getLogger(), storage, new java.io.File(getDataFolder(), "backups"));
        this.api = new BukkitPlayerDataSyncAPI(this);
        getServer().getServicesManager().register(PlayerDataSyncAPI.class, this.api, this, org.bukkit.plugin.ServicePriority.Normal);
        setupVault();
        setupRedis();
        setupDiscord();

        getServer().getMessenger().registerOutgoingPluginChannel(this, "pds:sync");
        getServer().getMessenger().registerIncomingPluginChannel(this, "pds:sync", (channel, player, message) -> {
            String msg = new String(message, StandardCharsets.UTF_8);
            if (msg.startsWith("save:")) {
                // Save handshake: answer once the save has finished, failed or was skipped, so the
                // proxy can let the player connect to the next server. The answer repeats what came
                // after "save:" (uuid and, from 26.12-Alpha.3 proxies, a request id).
                String ack = "saved:" + msg.substring("save:".length());
                // Items on the cursor or in the crafting grid are not part of the inventory yet.
                player.closeInventory();
                CompletableFuture<Void> save;
                try {
                    save = syncManager.handleQuit(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player));
                } catch (RuntimeException e) {
                    save = CompletableFuture.failedFuture(e);
                }
                save.whenComplete((unused, ex) -> tasks.player(player, () -> {
                    if (player.isOnline()) {
                        player.sendPluginMessage(this, "pds:sync", ack.getBytes(StandardCharsets.UTF_8));
                    }
                }));
            } else if (msg.startsWith("load:")) {
                // The join event already loads. Only act if that has not happened yet: a client can
                // send this message too, and reloading on demand would let it reset its own state.
                java.util.UUID uuid = player.getUniqueId();
                if (!syncManager.isLoaded(uuid) && !syncManager.isSyncInProgress(uuid)) {
                    syncManager.handleJoin(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player));
                }
            }
        });

        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(new de.craftingstudiopro.playerDataSyncReloaded.plugin.LoadLockListener(this), this);

        org.bukkit.command.PluginCommand command = getCommand("playerdatasync");
        if (command != null) {
            de.craftingstudiopro.playerDataSyncReloaded.plugin.command.PDSCommand handler =
                    new de.craftingstudiopro.playerDataSyncReloaded.plugin.command.PDSCommand(this);
            command.setExecutor(handler);
            command.setTabCompleter(handler);
        } else {
            getLogger().warning("Could not register /playerdatasync command because plugin.yml mapping is missing.");
        }

        // Initialize bStats
        new org.bstats.bukkit.Metrics(this, 30594);

        // Run Update Checker
        new de.craftingstudiopro.playerDataSyncReloaded.plugin.util.UpdateChecker(this).check();

        metrics.ready();


        startAutoSaveTask();

        // Players already online (Bukkit /reload, plugin managers) never fire a join for us: load them now.
        for (Player player : Bukkit.getOnlinePlayers()) {
            tasks.player(player, () -> syncManager.handleJoin(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player)));
        }
        if (de.craftingstudiopro.playerDataSyncReloaded.plugin.Tasks.isFolia()) {
            getLogger().info("Running on Folia: player data is read and applied on each player's region thread.");
        }

        getLogger().info("PlayerDataSyncReloaded version " + getPluginMeta().getVersion() + " enabled.");
    }

    private boolean setupVersionHandler() {
        String bukkitVersion = Bukkit.getBukkitVersion();

        getLogger().info("Detected Bukkit Version: " + bukkitVersion);

        try {
            // Pick the newest handler at or below the server version: 26.1 without a patch number,
            // 26.1.3 or 26.3 used to fall through to the 1.21 handler.
            String handler = de.craftingstudiopro.playerDataSyncReloaded.common.util.Versions.paperHandlerFor(bukkitVersion);
            int[] parsed = de.craftingstudiopro.playerDataSyncReloaded.common.util.Versions.parseMinecraft(bukkitVersion);
            if (handler == null) {
                getLogger().severe("Server version " + bukkitVersion + " is older than 1.20 and not supported.");
                return false;
            }
            if (parsed == null) {
                getLogger().warning("Could not read the server version '" + bukkitVersion + "'. Using the 26.2 handler.");
            } else if (de.craftingstudiopro.playerDataSyncReloaded.common.util.Versions.compareMinecraft(parsed, 26, 3, 0) >= 0) {
                getLogger().warning("Server version " + bukkitVersion + " is newer than the last tested one (26.2). Using the 26.2 handler.");
            }
            switch (handler) {
                case "v26_2":
                    this.versionHandler = new de.craftingstudiopro.playerDataSyncReloaded.v26_2.VersionHandlerImpl();
                    break;
                case "v26_1":
                    this.versionHandler = new de.craftingstudiopro.playerDataSyncReloaded.v26_1.VersionHandlerImpl();
                    break;
                case "v1_21_R1":
                    this.versionHandler = new de.craftingstudiopro.playerDataSyncReloaded.v1_21_R1.VersionHandlerImpl();
                    break;
                default:
                    this.versionHandler = new de.craftingstudiopro.playerDataSyncReloaded.v1_20_R1.VersionHandlerImpl();
                    break;
            }
            return true;
        } catch (NoClassDefFoundError | Exception e) {
            getLogger().log(java.util.logging.Level.SEVERE, "Version handler setup failed. This is likely due to missing version-specific code in the jar.", e);
            return false;
        }
    }

    private void setupRedis() {
        if (this.redisManager != null) {
            this.redisManager.close();
            this.redisManager = null;
        }
        this.syncManager.clearRedisManager();

        FileConfiguration config = getConfig();
        if (config.getBoolean("redis.enabled", false)) {
            String host = config.getString("redis.host", "localhost");
            int port = config.getInt("redis.port", 6379);
            String password = config.getString("redis.password", "");
            boolean ssl = config.getBoolean("redis.ssl", false);

            this.redisManager = new de.craftingstudiopro.playerDataSyncReloaded.common.redis.RedisManager(getLogger(), host, port, password, ssl);
            try {
                this.redisManager.init();
                this.syncManager.setRedisManager(this.redisManager);
                debug("Redis Pub/Sub subscription initialized.");
                getLogger().info("\u00A7aRedis synchronization enabled!");
            } catch (Exception e) {
                getLogger().severe("\u00A7cCould not connect to Redis! Synchronization might be delayed.");
                this.redisManager = null;
                this.syncManager.clearRedisManager();
            }
        }
    }
    private boolean setupStorage() {
        FileConfiguration config = getConfig();
        ConfigurationSection dbConfig = config.getConfigurationSection("storage");
        if (dbConfig == null) return false;

        String type = dbConfig.getString("type", "mysql").toLowerCase();
        String host = dbConfig.getString("host", "localhost");
        int port = dbConfig.getInt("port", 3306);
        String database = dbConfig.getString("database", "minecraft");
        String user = dbConfig.getString("username", "root");
        String password = dbConfig.getString("password", "");
        String connectionUrl = dbConfig.getString("connection_url", "");
        String encryptionKey = config.getString("security.encryption_key", "");

        if (type.equals("mongodb")) {
            MongoStorage mongo = new MongoStorage(getLogger(), connectionUrl, database);
            mongo.setEncryptionKey(encryptionKey);
            storage = mongo;
        } else {
            SqlStorage sql = new SqlStorage(getLogger(), type, host, port, database, user, password);
            sql.setEncryptionKey(encryptionKey);
            storage = sql;
        }

        try {
            storage.init();
            return true;
        } catch (Exception e) {
            getLogger().severe("§cCould not connect to the database!");
            getLogger().severe("§cPlease check your credentials in the §fconfig.yml§c.");
            // We only log the detailed error in debug mode or just keep it simple
            return false;
        }
    }

    private void sendBanner() {
        String version = getPluginMeta().getVersion();
        String authors = "CraftingStudioPro, DerGamer09";

        Bukkit.getConsoleSender().sendMessage("§b");
        Bukkit.getConsoleSender().sendMessage("§b  ____  ____   ____    ____  _____ _      ___  ____  ____  _____ ____  ");
        Bukkit.getConsoleSender().sendMessage("§b |  _ \\|  _  | / ___|  |  _ \\| ____| |    / _ \\|  _ \\|  _ \\| ____|  _ \\ ");
        Bukkit.getConsoleSender().sendMessage("§b | |_) | | | | \\___ \\  | |_) |  _| | |   | | | | |_) | | | |  _| | | | |");
        Bukkit.getConsoleSender().sendMessage("§b |  __/| |_| |  ___) | |  _ <| |___| |___| |_| |  _ <| |_| | |___| |_| |");
        Bukkit.getConsoleSender().sendMessage("§b |_|   |_____/ |____/  |_| \\_\\_____|_____|\\___/|_| \\_\\____/|_____|____/ ");
        Bukkit.getConsoleSender().sendMessage("§b ");
        Bukkit.getConsoleSender().sendMessage("§8 > §fVersion: §d" + version);
        Bukkit.getConsoleSender().sendMessage("§8 > §fAuthors: §b" + authors);
        Bukkit.getConsoleSender().sendMessage("§8 > §fStatus:  §aRunning on " + Bukkit.getServer().getName());
        Bukkit.getConsoleSender().sendMessage("§8 > §fChannel: §aRelease");
        Bukkit.getConsoleSender().sendMessage("§b");
    }

    @Override
    public void onDisable() {
        if (autoSaveTask != null) {
            autoSaveTask.cancel();
            autoSaveTask = null;
        }
        tasks.cancelAll();
        // Paper disables plugins before it kicks the players, so the quit event never saves them.
        saveOnShutdown();
        if (storage != null) {
            storage.close();
        }
        if (redisManager != null) {
            redisManager.close();
        }
        if (syncManager != null) {
            syncManager.clearRedisManager();
            syncManager.clearDiscordManager();
        }
        getServer().getServicesManager().unregisterAll(this);
    }
    private void setupDiscord() {
        this.discordManager = null;
        this.syncManager.clearDiscordManager();

        FileConfiguration config = getConfig();
        if (config.getBoolean("discord.enabled", false)) {
            String webhookUrl = config.getString("discord.webhook_url", "");
            String username = config.getString("discord.username", "PlayerDataSync");
            String avatarUrl = config.getString("discord.avatar_url", "");

            this.discordManager = new de.craftingstudiopro.playerDataSyncReloaded.common.util.DiscordWebhookManager(
                getLogger(), webhookUrl, username, avatarUrl, true
            );
            this.syncManager.setDiscordManager(this.discordManager);
            getLogger().info("\u00A7aDiscord webhook integration enabled!");
        }
    }
    private void setupVault() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return;
        org.bukkit.plugin.RegisteredServiceProvider<net.milkbowl.vault.economy.Economy> rsp = getServer().getServicesManager().getRegistration(net.milkbowl.vault.economy.Economy.class);
        if (rsp == null) return;
        this.economy = rsp.getProvider();
        this.syncManager.setEconomy(this.economy);
        getLogger().info("§aVault Economy detected and linked!");
    }

    public void debug(String message) {
        if (getConfig().getBoolean("debug", false)) {
            getLogger().info("§7[DEBUG] " + message);
        }
    }

    public SyncManager getSyncManager() {
        return syncManager;
    }

    private void startAutoSaveTask() {
        if (autoSaveTask != null) {
            autoSaveTask.cancel();
            autoSaveTask = null;
        }

        FileConfiguration config = getConfig();
        if (!config.getBoolean("autosave.enabled", true)) return;

        long interval = config.getLong("autosave.interval", 300) * 20L; // Convert seconds to ticks

        autoSaveTask = tasks.asyncTimer(() -> {
            debug("Starting auto-save for all players...");
            for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
                // Captured on the thread that owns the player (Paper: main thread).
                tasks.player(player, () -> {
                    if (player.isOnline()) {
                        syncManager.handleQuit(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player), true); // True = isAutosave
                    }
                });
            }
        }, interval);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        syncManager.handleJoin(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(event.getPlayer()));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        syncManager.handleDisconnect(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(event.getPlayer()));
    }

    /** Saves every online player; storage.close() then waits for the pending writes. */
    private void saveOnlinePlayers() {
        if (syncManager == null) {
            return;
        }
        List<de.craftingstudiopro.playerDataSyncReloaded.api.PDSPlayer> players = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            players.add(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player));
        }
        if (!players.isEmpty()) {
            getLogger().info("Saving data for " + players.size() + " online player(s)...");
            syncManager.saveAll(players);
        }
    }

    private void saveOnShutdown() {
        if (syncManager == null) {
            return;
        }
        List<de.craftingstudiopro.playerDataSyncReloaded.api.PDSPlayer> players = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            players.add(new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player));
        }
        if (!players.isEmpty()) {
            getLogger().info("Saving data for " + players.size() + " online player(s)...");
        }
        // Also marks the manager as stopping, so a quit event that still fires does not save again.
        syncManager.shutdown(players);
    }

    public void reloadPlugin() {
        if (autoSaveTask != null) {
            autoSaveTask.cancel();
            autoSaveTask = null;
        }
        SyncManager previous = syncManager;
        saveOnlinePlayers();
        if (storage != null) {
            storage.close();
        }
        if (redisManager != null) {
            redisManager.close();
            redisManager = null;
        }

        reloadConfig();

        if (!setupVersionHandler()) {
            getLogger().severe("\u00A7cCould not support your server version during reload! Disabling the plugin.");
            // The old manager works on the closed storage: drop it so onDisable does not save through it.
            syncManager = null;
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        if (!setupStorage()) {
            getLogger().severe("\u00A7cFailed to re-initialize storage! Disabling the plugin.");
            syncManager = null;
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        this.platform = new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPlatform(this);
        this.syncManager = new SyncManager(this.platform, storage, versionHandler);
        for (Player player : Bukkit.getOnlinePlayers()) {
            de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer pdsPlayer = new de.craftingstudiopro.playerDataSyncReloaded.plugin.BukkitPDSPlayer(player);
            if (previous != null && previous.isLoaded(player.getUniqueId())) {
                // The new SyncManager has never loaded these players; without this every save would be refused.
                syncManager.markLoaded(pdsPlayer);
            } else {
                // Their load had not finished (or failed): load now instead of treating stale local data as current.
                syncManager.handleJoin(pdsPlayer);
            }
        }
        this.backupManager = new de.craftingstudiopro.playerDataSyncReloaded.common.BackupManager(getLogger(), storage, new java.io.File(getDataFolder(), "backups"));
        this.api = new BukkitPlayerDataSyncAPI(this);
        getServer().getServicesManager().unregisterAll(this);
        getServer().getServicesManager().register(PlayerDataSyncAPI.class, this.api, this, org.bukkit.plugin.ServicePriority.Normal);
        setupVault();
        setupRedis();
        setupDiscord();
        startAutoSaveTask();

        getLogger().info("\u00A7aPlugin successfully reloaded.");
    }
    public de.craftingstudiopro.playerDataSyncReloaded.common.BackupManager getBackupManager() {
        return backupManager;
    }

    public void startMigration(org.bukkit.command.CommandSender sender) {
        FileConfiguration config = getConfig();
        ConfigurationSection migConfig = config.getConfigurationSection("migration");
        if (migConfig == null) {
            sender.sendMessage("§cMigration target not configured in config.yml.");
            return;
        }

        Storage targetStorage;
        String type = migConfig.getString("type", "mysql").toLowerCase();
        String host = migConfig.getString("host", "localhost");
        int port = migConfig.getInt("port", 3306);
        String database = migConfig.getString("database", "minecraft");
        String user = migConfig.getString("username", "root");
        String password = migConfig.getString("password", "");
        String connectionUrl = migConfig.getString("connection_url", "");
        String encryptionKey = config.getString("security.encryption_key", "");

        if (type.equals("mongodb")) {
            targetStorage = new MongoStorage(getLogger(), connectionUrl, database);
        } else {
            targetStorage = new SqlStorage(getLogger(), type, host, port, database, user, password);
        }

        if (targetStorage instanceof MongoStorage) ((MongoStorage) targetStorage).setEncryptionKey(encryptionKey);
        if (targetStorage instanceof SqlStorage) ((SqlStorage) targetStorage).setEncryptionKey(encryptionKey);

        try {
            targetStorage.init();
            Migrator migrator = new Migrator(getLogger(), this.storage, targetStorage);
            migrator.setLegacy(config.getBoolean("migration.legacy", false));

            migrator.run().thenRun(() -> {
                sender.sendMessage("§aMigration finished! Please update your §fconfig.yml §ato the new storage and reload.");
                targetStorage.close();
            }).exceptionally(ex -> {
                sender.sendMessage("§cMigration failed: " + ex.getMessage());
                targetStorage.close();
                return null;
            });
        } catch (Exception e) {
            sender.sendMessage("§cCould not connect to the migration target database.");
        }
    }
    public PlayerDataSyncAPI getApi() {
        return api;
    }

    public void setDebugMode(boolean enabled) {
        getConfig().set("debug", enabled);
        saveConfig();
    }

    public boolean isRedisEnabled() {
        return redisManager != null;
    }

    public de.craftingstudiopro.playerDataSyncReloaded.plugin.Tasks getTasks() {
        return tasks;
    }

    public boolean isDiscordEnabled() {
        return discordManager != null;
    }

    public boolean isAutosaveEnabled() {
        return autoSaveTask != null && !autoSaveTask.isCancelled();
    }

    public String getStorageType() {
        String configured = getConfig().getString("storage.type", "unknown");
        return configured == null ? "unknown" : configured.toLowerCase(java.util.Locale.ROOT);
    }

    public Storage getStorage() {
        return storage;
    }
}
