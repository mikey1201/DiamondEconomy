package com.mikey1201.commands;

import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.DiamondEconomy;
import com.mikey1201.config.ConfigManager;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.MysqlStorage;
import com.mikey1201.storage.SqliteToMysqlMigrator;
import com.mikey1201.storage.StorageProvider.MigrationReport;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.SchedulerAdapter;

public class DiamondEconomyCommand implements CommandExecutor {

    private final DiamondEconomy plugin;
    private final ConfigManager configManager;
    private final EconomyService economyService;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final AtomicBoolean migrating = new AtomicBoolean(false);

    public DiamondEconomyCommand(
            DiamondEconomy plugin,
            ConfigManager configManager,
            EconomyService economyService,
            MessageManager messages,
            SchedulerAdapter scheduler
    ) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.economyService = economyService;
        this.messages = messages;
        this.scheduler = scheduler;
    }

    @Override
    @SuppressWarnings("deprecation")
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("diamondeconomy.reload") && !sender.hasPermission("diamondeconomy.admin")) {
            messages.send(sender, "errors.no-permission");
            return true;
        }

        if (args.length == 0) {
            messages.send(sender, "plugin.version",
                    "{version}", plugin.getDescription().getVersion(),
                    "{storage}", economyService.storage().backendName());
            return true;
        }

        if (args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("diamondeconomy.reload")) {
                messages.send(sender, "errors.no-permission");
                return true;
            }
            // Validate BOTH config.yml and messages.yml before committing either snapshot (atomic reload)
            ConfigManager.PreparedReload cfgStage = configManager.prepareReload();
            MessageManager.PreparedMessages msgStage = messages.prepareReload();
            if (!cfgStage.success() || !msgStage.success()) {
                String which = (!cfgStage.success() && !msgStage.success()) ? "config.yml & messages.yml"
                        : (!cfgStage.success() ? "config.yml" : "messages.yml");
                String reason = !cfgStage.success() && cfgStage.errorMessage() != null
                        ? cfgStage.errorMessage()
                        : (msgStage.errorMessage() != null ? msgStage.errorMessage() : "See console for details");
                messages.send(sender, "reload.failed",
                        "{file}", which,
                        "{reason}", reason);
                return true;
            }

            configManager.commit(cfgStage.config());
            messages.commit(msgStage.config());
            economyService.invalidateAllCaches();
            plugin.reconcileAuditPruneTask();

            messages.send(sender, "reload.success");
            if (cfgStage.storageChanged()) {
                messages.send(sender, "reload.storage-restart-warning");
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("migrate")) {
            return handleMigrate(sender, label, args);
        }

        messages.send(sender, "errors.usage-main", "{label}", label);
        return true;
    }

    private boolean handleMigrate(CommandSender sender, String label, String[] args) {
        if (!sender.hasPermission("diamondeconomy.admin")) {
            messages.send(sender, "errors.no-permission");
            return true;
        }
        if (args.length < 2 || args.length > 3 || !args[1].equalsIgnoreCase("mysql")) {
            messages.send(sender, "migrate.usage", "{label}", label);
            return true;
        }
        boolean overwrite = false;
        boolean dryRun = false;
        if (args.length == 3) {
            if (args[2].equalsIgnoreCase("overwrite")) {
                overwrite = true;
            } else if (args[2].equalsIgnoreCase("dryrun")) {
                dryRun = true;
            } else {
                messages.send(sender, "migrate.usage", "{label}", label);
                return true;
            }
        }

        if (!(economyService.storage() instanceof MysqlStorage targetMysql)) {
            messages.send(sender, "migrate.requires-mysql");
            return true;
        }

        // Live migrations require maintenance conditions: authorized server console only and zero online players.
        // Dry-runs are completely read-only (staged from a temp copy) and safe anytime.
        if (!dryRun) {
            if (!(sender instanceof ConsoleCommandSender)) {
                messages.send(sender, "migrate.console-only");
                return true;
            }
            if (!Bukkit.getOnlinePlayers().isEmpty()) {
                messages.send(sender, "migrate.players-online",
                        "{count}", String.valueOf(Bukkit.getOnlinePlayers().size()));
                return true;
            }
        }

        if (!migrating.compareAndSet(false, true)) {
            messages.send(sender, "migrate.in-progress");
            return true;
        }

        if (!dryRun) {
            // Freeze all local economy mutations and drain already-started local writes before migration starts.
            if (!economyService.enterMaintenanceAndDrain(5000L)) {
                migrating.set(false);
                messages.send(sender, "migrate.failed",
                        "{reason}", "Timed out waiting for active local database writes to finish. Try again.");
                return true;
            }
            if (!Bukkit.getOnlinePlayers().isEmpty()) {
                economyService.setMaintenanceMode(false);
                migrating.set(false);
                messages.send(sender, "migrate.players-online",
                        "{count}", String.valueOf(Bukkit.getOnlinePlayers().size()));
                return true;
            }
            plugin.getLogger().info("Maintenance mode enabled (all local writes drained) for SQLite -> MySQL migration. "
                    + "Ensure no other servers are actively writing to this MySQL database.");
        }

        messages.send(sender, "migrate.started");
        final boolean finalOverwrite = overwrite;
        final boolean finalDryRun = dryRun;

        boolean scheduled = false;
        try {
            scheduler.runAsync(() -> {
                try {
                    MigrationReport report = SqliteToMysqlMigrator.migrate(
                            plugin.getDataFolder(), targetMysql, finalOverwrite, finalDryRun, plugin.getLogger());
                    if (!finalDryRun) {
                        economyService.invalidateAllCaches();
                    }
                    String msgKey = finalDryRun ? "migrate.dry-run" : "migrate.success";
                    sendBack(sender, () -> {
                        messages.send(sender, msgKey,
                                "{imported}", String.valueOf(report.accountsImported()),
                                "{skipped}", String.valueOf(report.accountsIdenticalSkipped()),
                                "{conflicts}", String.valueOf(report.accountsConflicted()),
                                "{pending}", String.valueOf(report.pendingImported()),
                                "{audit}", String.valueOf(report.auditImported()),
                                "{source_total}", MoneyMath.format(report.sourceTotalCents()),
                                "{imported_total}", MoneyMath.format(report.importedTotalCents()));
                        if (report.accountsConflicted() > 0) {
                            messages.send(sender, "migrate.conflicts-warning",
                                    "{conflicts}", String.valueOf(report.accountsConflicted()));
                        }
                    });
                } catch (Exception e) {
                    String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    plugin.getLogger().severe("SQLite -> MySQL migration failed: " + reason);
                    sendBack(sender, () -> messages.send(sender, "migrate.failed", "{reason}", reason));
                } finally {
                    if (!finalDryRun) {
                        economyService.setMaintenanceMode(false);
                        plugin.getLogger().info("Maintenance mode disabled after migration.");
                    }
                    migrating.set(false);
                }
            });
            scheduled = true;
        } finally {
            if (!scheduled) {
                if (!finalDryRun) {
                    economyService.setMaintenanceMode(false);
                }
                migrating.set(false);
            }
        }
        return true;
    }

    private void sendBack(CommandSender sender, Runnable sendAction) {
        if (!plugin.isEnabled()) {
            return;
        }
        try {
            if (sender instanceof Player player) {
                scheduler.runOnEntity(player, () -> {
                    if (player.isOnline() && plugin.isEnabled()) {
                        sendAction.run();
                    }
                });
            } else {
                scheduler.runGlobal(() -> {
                    if (plugin.isEnabled()) {
                        sendAction.run();
                    }
                });
            }
        } catch (RuntimeException ignored) {
            // Plugin disabled concurrently during callback dispatch
        }
    }
}
