package com.mikey1201.listeners;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.ChatColor;
import org.bukkit.event.player.PlayerJoinEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.mikey1201.DiamondEconomy;
import com.mikey1201.utils.SchedulerAdapter;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit tests for {@link PlayerAccountListener}:
 * - Name sync on join never overwrites existing balance or flags.
 * - Pending offline payment notifications are delivered once on join.
 * - Disconnecting mid-join triggers the retired/offline callback and requeues notifications.
 * - Shutdown guard silently skips joins when the plugin is disabling.
 */
class PlayerAccountListenerTest {

    private ServerMock server;
    private DiamondEconomy plugin;

    @BeforeEach
    void setUp() {
        System.setProperty("diamondeconomy.disableExternalServices", "true");
        System.setProperty("bstats.relocatecheck", "false");
        server = MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    private void flush(SchedulerAdapter adapter) {
        assertTrue(adapter.awaitDbIdle(5000L), "DB pool should drain promptly");
        server.getScheduler().performTicks(1);
        assertTrue(adapter.awaitDbIdle(5000L), "Follow-up DB tasks should drain promptly");
        server.getScheduler().performTicks(1);
    }

    @Test
    void joinSyncsNameWithoutOverwritingBalanceAndDeliversOfflineNotificationOnce() {
        UUID senderUuid = UUID.randomUUID();
        PlayerMock target = server.addPlayer("RenamedHero");
        // Drain the plugin's own join listener cleanly before seeding test data
        flush(plugin.getScheduler());
        drainMessages(target);

        // Seed existing account with an older name, balance, and hidden flag
        plugin.getEconomyService().setBalanceCents(senderUuid, "Payer", true, 50_000L, null);
        plugin.getEconomyService().setBalanceCents(target.getUniqueId(), "OldHeroName", true, 12_345L, null);
        plugin.getEconomyService().toggleHidden(target.getUniqueId(), "OldHeroName");

        // Queue an offline payment notification for target
        assertTrue(plugin.getEconomyService().transferCents(
                senderUuid, "Payer",
                target.getUniqueId(), "OldHeroName", true,
                2_500L, false, true, null
        ).success());

        SchedulerAdapter adapter = new SchedulerAdapter(plugin);
        try {
            PlayerAccountListener listener = new PlayerAccountListener(
                    plugin.getEconomyService(),
                    plugin.getMessageManager(),
                    adapter,
                    plugin.getLogger(),
                    () -> false
            );
            listener.onPlayerJoin(new PlayerJoinEvent(target, Component.empty()));
            flush(adapter);

            // Name updated, balance preserved (123.45 + 25.00 = 148.45), hidden flag preserved
            var account = plugin.getEconomyService().getAccount(target.getUniqueId()).orElseThrow();
            assertEquals("RenamedHero", account.name());
            assertEquals(14_845L, account.balanceCents());
            assertTrue(account.hidden());

            // Offline notification delivered in chat once
            List<String> chat = drainMessages(target);
            assertTrue(chat.stream().anyMatch(m -> m.contains("25.00") && m.contains("Payer")),
                    "Expected offline payment notice in chat, got: " + chat);

            // Re-firing join must NOT deliver duplicate notification
            listener.onPlayerJoin(new PlayerJoinEvent(target, Component.empty()));
            flush(adapter);
            assertTrue(drainMessages(target).isEmpty(), "Pending notifications must never double-deliver");
        } finally {
            adapter.shutdownAndDrain(2000L);
        }
    }

    @Test
    void midJoinDisconnectRequeuesPendingNotificationForNextLogin() {
        UUID senderUuid = UUID.randomUUID();
        PlayerMock target = server.addPlayer("FastLeaver");
        flush(plugin.getScheduler());
        drainMessages(target);

        plugin.getEconomyService().setBalanceCents(senderUuid, "Payer", true, 10_000L, null);
        assertTrue(plugin.getEconomyService().transferCents(
                senderUuid, "Payer",
                target.getUniqueId(), "FastLeaver", true,
                1_500L, false, true, null
        ).success());

        SchedulerAdapter adapter = new SchedulerAdapter(plugin);
        try {
            PlayerAccountListener listener = new PlayerAccountListener(
                    plugin.getEconomyService(),
                    plugin.getMessageManager(),
                    adapter,
                    plugin.getLogger(),
                    () -> false
            );

            // 1. Trigger join -> wait ONLY for DB claim to finish (entity tick hasn't run yet!)
            listener.onPlayerJoin(new PlayerJoinEvent(target, Component.empty()));
            assertTrue(adapter.awaitDbIdle(5000L), "Async claim task should complete");

            // 2. Player disconnects BEFORE the entity-thread delivery tick executes
            target.disconnect();

            // 3. Run entity tick -> detects !isOnline(), fires onRetired, submits async requeue
            server.getScheduler().performTicks(1);
            assertTrue(adapter.awaitDbIdle(5000L), "Async requeue task should complete");

            // 4. Notification must still be present in DB for next login!
            var remaining = plugin.getEconomyService().claimPendingNotifications(target.getUniqueId());
            assertEquals(1, remaining.size(), "Mid-join disconnect must requeue undelivered notification");
            assertEquals(1_500L, remaining.get(0).amountCents());
        } finally {
            adapter.shutdownAndDrain(2000L);
        }
    }

    @Test
    void shutdownGuardSkipsJoinWorkCleanlyEvenWhenDatabaseIsDisconnected() {
        PlayerMock player = server.addPlayer("LateJoiner");
        flush(plugin.getScheduler());

        AtomicBoolean inactive = new AtomicBoolean(true);
        plugin.getStorageProvider().disconnect();

        SchedulerAdapter adapter = new SchedulerAdapter(plugin);
        try {
            PlayerAccountListener listener = new PlayerAccountListener(
                    plugin.getEconomyService(),
                    plugin.getMessageManager(),
                    adapter,
                    plugin.getLogger(),
                    inactive::get
            );

            assertDoesNotThrow(() -> {
                listener.onPlayerJoin(new PlayerJoinEvent(player, Component.empty()));
                flush(adapter);
            });
        } finally {
            adapter.shutdownAndDrain(2000L);
        }
    }

    @SuppressWarnings("deprecation")
    private List<String> drainMessages(PlayerMock p) {
        List<String> out = new ArrayList<>();
        while (true) {
            Component c;
            try {
                c = p.nextComponentMessage();
            } catch (NoSuchElementException e) {
                break;
            }
            if (c == null) break;
            out.add(ChatColor.stripColor(LegacyComponentSerializer.legacySection().serialize(c)));
        }
        return out;
    }
}
