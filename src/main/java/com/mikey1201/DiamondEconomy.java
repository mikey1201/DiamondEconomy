package com.mikey1201;

import java.sql.SQLException;

import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.Material;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;

import com.mikey1201.commands.BalanceCommand;
import com.mikey1201.commands.BaltopCommand;
import com.mikey1201.commands.DepositCommand;
import com.mikey1201.commands.DiamondEconomyCommand;
import com.mikey1201.commands.EcoCommand;
import com.mikey1201.commands.PayCommand;
import com.mikey1201.commands.PayToggleCommand;
import com.mikey1201.commands.WithdrawCommand;
import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;
import com.mikey1201.config.EconomyConfig.StorageType;
import com.mikey1201.hooks.PlaceholderApiHook;
import com.mikey1201.hooks.VaultHook;
import com.mikey1201.listeners.PlayerAccountListener;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.services.InventoryCurrencyService;
import com.mikey1201.storage.MysqlStorage;
import com.mikey1201.storage.SqliteStorage;
import com.mikey1201.storage.StorageProvider;
import com.mikey1201.utils.CommandTabCompleter;
import com.mikey1201.utils.SchedulerAdapter;
import com.mikey1201.utils.UpdateChecker;

public class DiamondEconomy extends JavaPlugin {

    private static final int BSTATS_ID = 29024;
    private static final String DISABLE_EXTERNAL_PROP = "diamondeconomy.disableExternalServices";

    private ConfigManager configManager;
    private StorageProvider storageProvider;
    private EconomyService economyService;
    private VaultHook vaultHook;
    private InventoryCurrencyService inventoryCurrencyService;
    private MessageManager messageManager;
    private SchedulerAdapter scheduler;
    private PlaceholderApiHook placeholderApiHook;
    private Metrics metrics;
    private Runnable pruneTaskCancel;
    private boolean initFailed = false;
    private boolean hasBeenDisabled = false;

    @Override
    public void onLoad() {
        if (!getDataFolder().exists()) {
            getDataFolder().mkdirs();
        }

        saveDefaultConfig();
        configManager = new ConfigManager(this);
        if (!configManager.isInitialLoadValid()) {
            initFailed = true;
            getLogger().severe("Invalid configuration in config.yml: " + configManager.initialLoadError()
                    + ". Refusing to enable economy to protect balances.");
            return;
        }
        EconomyConfig cfg = configManager.current();

        storageProvider = createStorageProvider(cfg);
        try {
            storageProvider.connect();
            storageProvider.initialize();
        } catch (SQLException e) {
            initFailed = true;
            getLogger().severe("Failed to initialize " + storageProvider.backendName()
                    + " storage! The plugin cannot function: " + e.getMessage());
            return;
        }

        economyService = new EconomyService(storageProvider, configManager);
        vaultHook = new VaultHook();
        vaultHook.hook(this, economyService, configManager, getLogger());
    }

    private StorageProvider createStorageProvider(EconomyConfig cfg) {
        if (cfg.storage().type() == StorageType.MYSQL) {
            return new MysqlStorage(getDataFolder(), cfg.storage().mysql(), getLogger());
        }
        return new SqliteStorage(getDataFolder(), getLogger());
    }

    @Override
    public void onEnable() {
        if (initFailed || storageProvider == null || economyService == null) {
            getLogger().severe("Critical components failed to load in onLoad. Disabling plugin.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // Support disable -> re-enable lifecycle cleanly
        if (hasBeenDisabled) {
            if (!storageProvider.isConnected()) {
                try {
                    storageProvider.connect();
                    storageProvider.initialize();
                } catch (SQLException e) {
                    getLogger().severe("Failed to reconnect " + storageProvider.backendName()
                            + " storage on re-enable: " + e.getMessage());
                    getServer().getPluginManager().disablePlugin(this);
                    return;
                }
            }
            economyService.invalidateAllCaches();
            if (vaultHook != null && !vaultHook.isHooked()) {
                vaultHook.hook(this, economyService, configManager, getLogger());
            }
            hasBeenDisabled = false;
        }

        // Fresh SchedulerAdapter per enable cycle carries its own lifecycle token + bounded DB pool
        SchedulerAdapter cycleScheduler = new SchedulerAdapter(this);
        this.scheduler = cycleScheduler;
        messageManager = new MessageManager(this, configManager);
        inventoryCurrencyService = new InventoryCurrencyService(economyService, getLogger());
        placeholderApiHook = new PlaceholderApiHook();

        registerCommands();

        placeholderApiHook.register(this, economyService, cycleScheduler.dbExecutor(), getLogger());

        boolean disableExternal = Boolean.getBoolean(DISABLE_EXTERNAL_PROP);
        if (!disableExternal && configManager.current().bstatsEnabled()) {
            this.metrics = new Metrics(this, BSTATS_ID);
            addBStatsCharts(this.metrics);
            getLogger().info("bStats metrics enabled. Thank you for helping!");
        } else {
            getLogger().info("bStats metrics disabled.");
        }

        if (!disableExternal) {
            new UpdateChecker(this, configManager, cycleScheduler).checkForUpdates();
        }

        getServer().getPluginManager().registerEvents(
                new PlayerAccountListener(
                        economyService,
                        messageManager,
                        cycleScheduler,
                        getLogger(),
                        () -> !cycleScheduler.isActive()
                ),
                this);

        reconcileAuditPruneTask();

        getLogger().info("DiamondEconomy has been enabled! (storage=" + storageProvider.backendName() + ")");
    }

    /**
     * Cancels any existing audit prune timer and starts a new one if enabled in
     * the active config snapshot. Safe to call from both {@link #onEnable()} and {@code /de reload}.
     */
    public synchronized void reconcileAuditPruneTask() {
        if (pruneTaskCancel != null) {
            try {
                pruneTaskCancel.run();
            } catch (Throwable ignored) {
            }
            pruneTaskCancel = null;
        }
        SchedulerAdapter activeScheduler = this.scheduler;
        if (activeScheduler == null || !activeScheduler.isActive()) {
            return;
        }
        EconomyConfig cfg = configManager.current();
        if (!cfg.auditLog().enabled() || cfg.auditLog().retentionDays() <= 0) {
            return;
        }
        long periodSeconds = cfg.auditLog().pruneIntervalMinutes() * 60L;
        pruneTaskCancel = activeScheduler.runAsyncRepeating(() -> {
            if (!activeScheduler.isActive() || !isEnabled()) {
                return;
            }
            activeScheduler.submitDbTask(() -> {
                if (!activeScheduler.isActive() || !isEnabled()) {
                    return;
                }
                try {
                    int pruned = economyService.pruneExpiredAuditLogs();
                    if (pruned > 0) {
                        getLogger().fine("Pruned " + pruned + " expired audit log entries.");
                    }
                } catch (Exception e) {
                    if (activeScheduler.isActive()) {
                        getLogger().warning("Audit log pruning failed: " + e.getMessage());
                    }
                }
            });
        }, 60L, periodSeconds);
    }

    private void addBStatsCharts(Metrics metrics) {
        metrics.addCustomChart(new SimplePie("used_item", () -> {
            Material mat = configManager.current().currencyItem();
            return mat == null ? "NULL_MATERIAL" : mat.name();
        }));
        metrics.addCustomChart(new SimplePie("storage_type", () -> storageProvider.backendName()));
        metrics.addCustomChart(new SimplePie("papi_enabled", () ->
                String.valueOf(placeholderApiHook != null && placeholderApiHook.isRegistered())));
        metrics.addCustomChart(new SimplePie("custom_item_protection", () ->
                String.valueOf(configManager.current().customItemProtection().enabled())));
        metrics.addCustomChart(new SimplePie("offline_pay", () ->
                String.valueOf(configManager.current().pay().allowOffline())));
    }

    private void registerCommands() {
        TabCompleter tabCompleter = new CommandTabCompleter();

        bindCommand("balance", new BalanceCommand(economyService, messageManager, scheduler, getLogger()), tabCompleter);
        bindCommand("deposit", new DepositCommand(inventoryCurrencyService, configManager, messageManager), tabCompleter);
        bindCommand("withdraw", new WithdrawCommand(inventoryCurrencyService, configManager, messageManager), tabCompleter);
        bindCommand("pay", new PayCommand(economyService, configManager, messageManager, scheduler, getLogger()), tabCompleter);
        bindCommand("paytoggle", new PayToggleCommand(economyService, messageManager, scheduler, getLogger()), tabCompleter);
        bindCommand("baltop", new BaltopCommand(economyService, configManager, messageManager, scheduler, getLogger()), tabCompleter);
        bindCommand("eco", new EcoCommand(economyService, messageManager, scheduler, getLogger()), tabCompleter);
        bindCommand("diamondeconomy", new DiamondEconomyCommand(this, configManager, economyService, messageManager, scheduler), tabCompleter);
    }

    private void bindCommand(String name, org.bukkit.command.CommandExecutor executor, TabCompleter completer) {
        PluginCommand cmd = getCommand(name);
        if (cmd != null) {
            cmd.setExecutor(executor);
            cmd.setTabCompleter(completer);
        } else {
            getLogger().warning("Command '/" + name + "' missing from plugin.yml!");
        }
    }

    @Override
    public void onDisable() {
        hasBeenDisabled = true;
        SchedulerAdapter currentScheduler = this.scheduler;
        if (currentScheduler != null) {
            // Stop scheduling new work and drain in-flight DB tasks BEFORE closing storage!
            currentScheduler.shutdownAndDrain(3000L);
        }
        reconcileAuditPruneTask();
        if (metrics != null) {
            try {
                metrics.shutdown();
            } catch (Throwable ignored) {
            }
            metrics = null;
        }
        if (placeholderApiHook != null) {
            placeholderApiHook.unregister();
        }
        if (vaultHook != null) {
            vaultHook.unhook(this);
        }
        if (storageProvider != null) {
            storageProvider.disconnect();
        }
        getLogger().info("DiamondEconomy has been disabled.");
    }

    // ---- Internal / test accessors ----

    public ConfigManager getConfigManager() {
        return configManager;
    }

    public StorageProvider getStorageProvider() {
        return storageProvider;
    }

    public EconomyService getEconomyService() {
        return economyService;
    }

    public MessageManager getMessageManager() {
        return messageManager;
    }

    public SchedulerAdapter getScheduler() {
        return scheduler;
    }
}
