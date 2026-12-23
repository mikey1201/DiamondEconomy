package com.mikey1201.commands;

import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider.BalanceEntry;
import com.mikey1201.storage.StorageProvider.BaltopPage;
import com.mikey1201.utils.InputUtils;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.SchedulerAdapter;

public class BaltopCommand implements CommandExecutor {

    private final EconomyService economyService;
    private final ConfigManager configManager;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final Logger logger;

    public BaltopCommand(
            EconomyService economyService,
            ConfigManager configManager,
            MessageManager messages,
            SchedulerAdapter scheduler,
            Logger logger
    ) {
        this.economyService = economyService;
        this.configManager = configManager;
        this.messages = messages;
        this.scheduler = scheduler;
        this.logger = logger;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("toggle")) {
            if (!sender.hasPermission("diamondeconomy.toggle")) {
                messages.send(sender, "errors.no-permission");
                return true;
            }
            if (!(sender instanceof Player player)) {
                messages.send(sender, "errors.player-only");
                return true;
            }

            UUID uuid = player.getUniqueId();
            String name = player.getName();
            if (!scheduler.submitMutationTaskForSender(player, () -> {
                try {
                    boolean isNowHidden = economyService.toggleHidden(uuid, name);
                    scheduler.sendOnSenderThread(player,
                            () -> messages.send(player, isNowHidden ? "toggle.hidden" : "toggle.visible"));
                } catch (EconomyService.MaintenanceModeException e) {
                    scheduler.sendOnSenderThread(player, () -> messages.send(player, "errors.maintenance-mode"));
                } catch (DatabaseException e) {
                    logger.warning("DiamondEconomy: /baltop toggle failed for " + name + ": " + e.getMessage());
                    scheduler.sendOnSenderThread(player, () -> messages.send(player, "errors.unknown-error"));
                }
            })) {
                messages.send(player, "errors.busy");
            }
            return true;
        }

        int requestedPage = 1;
        if (args.length > 0) {
            try {
                requestedPage = InputUtils.parsePageNumber(args[0]);
            } catch (IllegalArgumentException e) {
                messages.send(sender, "errors.invalid-page", "{input}", args[0]);
                return true;
            }
        }

        final int page = requestedPage;
        final EconomyConfig cfg = configManager.current();

        if (!scheduler.submitDbTaskForSender(sender, () -> {
            BaltopPage pageData;
            try {
                pageData = economyService.getTopBalances(page, cfg);
            } catch (DatabaseException e) {
                logger.warning("DiamondEconomy: /baltop failed: " + e.getMessage());
                scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.unknown-error"));
                return;
            }

            scheduler.sendOnSenderThread(sender, () -> {
                if (pageData.totalAccounts() == 0) {
                    messages.send(sender, "baltop.empty");
                    return;
                }
                if (pageData.entries().isEmpty()) {
                    messages.send(sender, "errors.page-out-of-range",
                            "{page}", String.valueOf(pageData.page()),
                            "{pages}", String.valueOf(pageData.totalPages()));
                    return;
                }

                messages.send(sender, "baltop.header",
                        "{page}", String.valueOf(pageData.page()),
                        "{pages}", String.valueOf(pageData.totalPages()));

                if (cfg.baltop().showTotalCirculation()) {
                    messages.send(sender, "baltop.total",
                            "{total}", MoneyMath.formatCommas(pageData.totalCirculationCents()));
                }

                int startRank = (pageData.page() - 1) * cfg.baltop().pageSize() + 1;
                for (int i = 0; i < pageData.entries().size(); i++) {
                    BalanceEntry entry = pageData.entries().get(i);
                    String playerName = (entry.name() != null && !entry.name().isEmpty()) ? entry.name() : "Unknown";
                    messages.send(sender, "baltop.entry",
                            "{rank}", String.valueOf(startRank + i),
                            "{player}", playerName,
                            "{amount}", MoneyMath.format(entry.balanceCents()));
                }
            });
        })) {
            messages.send(sender, "errors.busy");
        }

        return true;
    }
}
