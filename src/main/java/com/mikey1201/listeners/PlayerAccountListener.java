package com.mikey1201.listeners;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import com.mikey1201.managers.DatabaseException;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider.PendingNotification;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.SchedulerAdapter;

/**
 * Handles player joins asynchronously on the bounded DB executor without stalling
 * the main server thread and without touching balance_cents.
 *
 * Atomically claims and delivers pending offline /pay notifications once,
 * wiring both Folia's {@code retired} callback and Bukkit's online check so
 * notifications are requeued if the player disconnects mid-login.
 */
public class PlayerAccountListener implements Listener {

    private final EconomyService economyService;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final Logger logger;
    private final BooleanSupplier isInactive;

    public PlayerAccountListener(
            EconomyService economyService,
            MessageManager messages,
            SchedulerAdapter scheduler,
            Logger logger,
            BooleanSupplier isInactive
    ) {
        this.economyService = economyService;
        this.messages = messages;
        this.scheduler = scheduler;
        this.logger = logger;
        this.isInactive = isInactive != null ? isInactive : () -> !scheduler.isActive();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (isInactive.getAsBoolean() || economyService.isMaintenanceMode()) {
            return;
        }
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getName();

        boolean accepted = scheduler.submitDbTask(() -> {
            if (isInactive.getAsBoolean() || economyService.isMaintenanceMode()) {
                return;
            }
            try {
                economyService.syncPlayerNameOnJoin(uuid, name);
                List<PendingNotification> pending = economyService.claimPendingNotifications(uuid);
                if (pending.isEmpty()) {
                    return;
                }
                if (isInactive.getAsBoolean()) {
                    requeueSafely(pending, name);
                    return;
                }
                // Guard so requeue runs at most once even if both retired & exception paths fire
                AtomicBoolean requeued = new AtomicBoolean(false);
                Runnable onRetired = () -> {
                    if (requeued.compareAndSet(false, true)) {
                        requeueAsync(pending, name);
                    }
                };
                try {
                    scheduler.runOnEntity(player, () -> {
                        if (!player.isOnline() || isInactive.getAsBoolean()) {
                            onRetired.run();
                            return;
                        }
                        for (PendingNotification n : pending) {
                            messages.send(player, "pay.offline-received",
                                    "{amount}", MoneyMath.format(n.amountCents()),
                                    "{player}", n.senderName());
                        }
                    }, onRetired);
                } catch (RuntimeException schedErr) {
                    if (!isInactive.getAsBoolean()) {
                        logger.warning("Could not dispatch offline notification for " + name + ": " + schedErr);
                    }
                    if (requeued.compareAndSet(false, true)) {
                        requeueSafely(pending, name);
                    }
                }
            } catch (DatabaseException e) {
                if (!isInactive.getAsBoolean()) {
                    logger.warning("Could not sync account for " + name + ": " + e.getMessage());
                }
            }
        });
        if (!accepted && !isInactive.getAsBoolean()) {
            logger.warning("Could not queue join sync for " + name + ": DB task queue is full.");
        }
    }

    private void requeueAsync(List<PendingNotification> pending, String playerName) {
        if (isInactive.getAsBoolean()) {
            requeueSafely(pending, playerName);
            return;
        }
        if (!scheduler.submitDbTask(() -> requeueSafely(pending, playerName))) {
            requeueSafely(pending, playerName);
        }
    }

    private void requeueSafely(List<PendingNotification> pending, String playerName) {
        try {
            economyService.requeuePendingNotifications(pending);
        } catch (DatabaseException e) {
            if (!isInactive.getAsBoolean()) {
                logger.warning("Could not requeue undelivered notifications for " + playerName + ": " + e.getMessage());
            }
        }
    }
}
