package com.mikey1201.commands;

import java.util.Locale;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.InventoryCurrencyService;
import com.mikey1201.services.InventoryCurrencyService.DepositOutcome;
import com.mikey1201.utils.InputUtils;
import com.mikey1201.utils.MoneyMath;

public class DepositCommand implements CommandExecutor {

    private final InventoryCurrencyService inventoryService;
    private final ConfigManager configManager;
    private final MessageManager messages;

    public DepositCommand(
            InventoryCurrencyService inventoryService,
            ConfigManager configManager,
            MessageManager messages
    ) {
        this.inventoryService = inventoryService;
        this.configManager = configManager;
        this.messages = messages;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "errors.player-only");
            return true;
        }
        if (args.length != 1) {
            messages.send(player, "errors.usage-amount", "{label}", label);
            return true;
        }

        // Capture a single immutable config snapshot for the entire command
        EconomyConfig cfg = configManager.current();
        Integer requested = null;

        if (!args[0].equalsIgnoreCase("all")) {
            if (InputUtils.isFractionalDecimal(args[0])) {
                messages.send(player, "errors.fractional-items");
                return true;
            }
            try {
                requested = InputUtils.parsePositiveWholeInt(args[0]);
            } catch (IllegalArgumentException e) {
                messages.send(player, "errors.invalid-number", "{input}", args[0]);
                return true;
            }
        }

        DepositOutcome outcome = inventoryService.deposit(player, requested, cfg);
        switch (outcome.status()) {
            case ZERO_ITEMS -> {
                messages.send(player, "errors.zero-deposit",
                        "{currency}", cfg.currencyItem().name().toLowerCase(Locale.ROOT).replace("_", " "));
                if (outcome.skippedCustomItems() > 0) {
                    messages.send(player, "deposit.custom-items-skipped",
                            "{count}", String.valueOf(outcome.skippedCustomItems()));
                }
            }
            case INSUFFICIENT_ITEMS -> {
                messages.send(player, "errors.insufficient-items",
                        "{amount}", String.valueOf(outcome.availableUnits()));
                if (outcome.skippedCustomItems() > 0) {
                    messages.send(player, "deposit.custom-items-skipped",
                            "{count}", String.valueOf(outcome.skippedCustomItems()));
                }
            }
            case OVERFLOW -> messages.send(player, "errors.amount-overflow");
            case MAINTENANCE -> messages.send(player, "errors.maintenance-mode");
            case DATABASE_ERROR -> messages.send(player, "errors.unknown-error");
            case SUCCESS -> {
                messages.send(player, "deposit.success", "{amount}", String.valueOf(outcome.depositedUnits()));
                messages.send(player, "deposit.new-balance", "{amount}", MoneyMath.format(outcome.newBalanceCents()));
                if (outcome.skippedCustomItems() > 0) {
                    messages.send(player, "deposit.custom-items-skipped",
                            "{count}", String.valueOf(outcome.skippedCustomItems()));
                }
            }
        }
        return true;
    }
}
