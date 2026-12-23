package com.mikey1201.commands;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.InventoryCurrencyService;
import com.mikey1201.services.InventoryCurrencyService.WithdrawOutcome;
import com.mikey1201.utils.InputUtils;
import com.mikey1201.utils.MoneyMath;

public class WithdrawCommand implements CommandExecutor {

    private final InventoryCurrencyService inventoryService;
    private final ConfigManager configManager;
    private final MessageManager messages;

    public WithdrawCommand(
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

        WithdrawOutcome outcome = inventoryService.withdraw(player, requested, cfg);
        switch (outcome.status()) {
            case UNDER_ONE -> messages.send(player, "withdraw.under-one",
                    "{amount}", MoneyMath.format(outcome.currentBalanceCents()));
            case INSUFFICIENT_FUNDS -> messages.send(player, "errors.insufficient-funds");
            case INVENTORY_FULL -> messages.send(player, "errors.inventory-full");
            case MAINTENANCE -> messages.send(player, "errors.maintenance-mode");
            case DATABASE_ERROR -> messages.send(player, "errors.unknown-error");
            case PARTIAL_SUCCESS -> {
                messages.send(player, "withdraw.partial", "{amount}", String.valueOf(outcome.withdrawnUnits()));
                messages.send(player, "withdraw.new-balance", "{amount}", MoneyMath.format(outcome.newBalanceCents()));
            }
            case SUCCESS -> {
                messages.send(player, "withdraw.success", "{amount}", String.valueOf(outcome.withdrawnUnits()));
                messages.send(player, "withdraw.new-balance", "{amount}", MoneyMath.format(outcome.newBalanceCents()));
            }
        }
        return true;
    }
}
