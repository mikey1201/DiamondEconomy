package com.mikey1201.commands;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.managers.DatabaseException;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.utils.SchedulerAdapter;

public class PayToggleCommand implements CommandExecutor {

    private final EconomyService economyService;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final Logger logger;
    // Per-player serialization prevents concurrent /paytoggle on/off commands from flipping each other
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public PayToggleCommand(
            EconomyService economyService,
            MessageManager messages,
            SchedulerAdapter scheduler,
            Logger logger
    ) {
        this.economyService = economyService;
        this.messages = messages;
        this.scheduler = scheduler;
        this.logger = logger;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "errors.player-only");
            return true;
        }
        if (!player.hasPermission("diamondeconomy.paytoggle")) {
            messages.send(player, "errors.no-permission");
            return true;
        }

        // Optional explicit state: /paytoggle on | /paytoggle off (default: flip)
        final Boolean explicitState;
        if (args.length == 0) {
            explicitState = null;
        } else if (args.length == 1 && args[0].equalsIgnoreCase("on")) {
            explicitState = Boolean.TRUE;
        } else if (args.length == 1 && args[0].equalsIgnoreCase("off")) {
            explicitState = Boolean.FALSE;
        } else {
            messages.send(player, "paytoggle.usage");
            return true;
        }

        UUID uuid = player.getUniqueId();
        String name = player.getName();
        if (!inFlight.add(uuid)) {
            messages.send(player, "errors.busy");
            return true;
        }

        boolean accepted = scheduler.submitMutationTask(() -> {
            try {
                boolean nowEnabled = (explicitState == null)
                        ? economyService.togglePayEnabled(uuid, name)
                        : economyService.setPayEnabled(uuid, name, explicitState);
                scheduler.sendOnSenderThread(player,
                        () -> messages.send(player, nowEnabled ? "paytoggle.enabled" : "paytoggle.disabled"));
            } catch (EconomyService.MaintenanceModeException e) {
                scheduler.sendOnSenderThread(player, () -> messages.send(player, "errors.maintenance-mode"));
            } catch (DatabaseException e) {
                logger.warning("DiamondEconomy: /paytoggle failed for " + name + ": " + e.getMessage());
                scheduler.sendOnSenderThread(player, () -> messages.send(player, "errors.unknown-error"));
            } finally {
                inFlight.remove(uuid);
            }
        });
        if (!accepted) {
            inFlight.remove(uuid);
            messages.send(player, "errors.busy");
        }
        return true;
    }
}
