package com.mikey1201.services;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import com.mikey1201.DiamondEconomy;
import com.mikey1201.hooks.DiamondEconomyExpansion;
import com.mikey1201.storage.StorageProvider;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies EconomyService caching invariants:
 * - PlaceholderAPI top-1..100 + total_supply share ONE cached DB query per window.
 * - syncPlayerNameOnJoin evicts stale cached balances (critical for MySQL proxy switches).
 */
class EconomyServiceCacheTest {

    private DiamondEconomy plugin;

    @BeforeEach
    void setUp() {
        System.setProperty("bstats.relocatecheck", "false");
        MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void placeholderApiTop25AndTotalSupplyHitStorageOnlyOnce() {
        StorageProvider delegate = plugin.getStorageProvider();
        for (int i = 1; i <= 25; i++) {
            delegate.setBalanceCents(UUID.randomUUID(), "Rich_" + i, true, (100 - i) * 100L, null);
        }

        AtomicInteger baltopQueries = new AtomicInteger(0);
        StorageProvider countingStorage = (StorageProvider) Proxy.newProxyInstance(
                StorageProvider.class.getClassLoader(),
                new Class<?>[]{StorageProvider.class},
                (proxy, method, args) -> {
                    if ("getTopBalances".equals(method.getName())) {
                        baltopQueries.incrementAndGet();
                    }
                    return method.invoke(delegate, args);
                }
        );

        EconomyService service = new EconomyService(countingStorage, plugin.getConfigManager());
        DiamondEconomyExpansion exp = new DiamondEconomyExpansion(plugin, service);

        for (int rank = 1; rank <= 25; rank++) {
            assertEquals("Rich_" + rank, exp.onRequest(null, "baltop_name_" + rank));
            assertFalse(exp.onRequest(null, "baltop_balance_" + rank).isEmpty());
            assertFalse(exp.onRequest(null, "baltop_balance_short_" + rank).isEmpty());
        }
        assertFalse(exp.onRequest(null, "total_supply").isEmpty());
        assertFalse(exp.onRequest(null, "total_supply_short").isEmpty());

        assertEquals(1, baltopQueries.get(),
                "All 25 baltop ranks + total_supply must share a single cached storage query");
    }

    @Test
    void syncPlayerNameOnJoinEvictsStaleCachedBalanceForCrossServerFreshness() {
        UUID u = UUID.randomUUID();
        StorageProvider storage = plugin.getStorageProvider();
        EconomyService service = plugin.getEconomyService();

        // Populate balanceCache with 100.00
        service.setBalanceCents(u, "Traveler", true, 10_000L, null);
        assertEquals(10_000L, service.getBalanceCents(u));

        // Simulate another backend server mutating the DB directly to 250.00
        storage.setBalanceCents(u, "Traveler", true, 25_000L, null);

        // Before join, short-TTL cache still holds 100.00
        assertEquals(10_000L, service.getBalanceCents(u));

        // On join, syncPlayerNameOnJoin must evict the stale cache entry
        service.syncPlayerNameOnJoin(u, "Traveler");
        assertEquals(25_000L, service.getBalanceCents(u),
                "Balance must reflect fresh DB value immediately after join sync");
    }

    @Test
    void staleConcurrentReadCannotOverwriteNewerCommittedWriteInBalanceCache() throws Exception {
        UUID u = UUID.randomUUID();
        StorageProvider delegate = plugin.getStorageProvider();
        delegate.setBalanceCents(u, "Racer", true, 1_000L, null);

        java.util.concurrent.CountDownLatch readStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowReadFinish = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean delayNextRead = new java.util.concurrent.atomic.AtomicBoolean(true);

        StorageProvider delayedStorage = (StorageProvider) Proxy.newProxyInstance(
                StorageProvider.class.getClassLoader(),
                new Class<?>[]{StorageProvider.class},
                (proxy, method, args) -> {
                    if ("getBalanceCents".equals(method.getName()) && delayNextRead.compareAndSet(true, false)) {
                        long staleVal = (Long) method.invoke(delegate, args);
                        readStarted.countDown();
                        allowReadFinish.await();
                        return staleVal;
                    }
                    return method.invoke(delegate, args);
                }
        );

        EconomyService service = new EconomyService(delayedStorage, plugin.getConfigManager());

        // Thread 1 starts a read when DB balance is 10.00 and pauses before caching
        Thread reader = new Thread(() -> service.getBalanceCents(u));
        reader.start();
        assertTrue(readStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // Thread 2 commits a write raising balance to 50.00
        assertTrue(service.setBalanceCents(u, "Racer", true, 5_000L, null).success());

        // Let the older paused read finish -> per-UUID version slot MUST reject publishing stale 10.00!
        allowReadFinish.countDown();
        reader.join(5000L);

        assertEquals(5_000L, service.getBalanceCents(u),
                "Older paused read must NEVER overwrite newer write in balanceCache");
    }

    @Test
    void ordinaryBalanceWritesDoNotWipeLeaderboardCacheWithinTtl() {
        StorageProvider delegate = plugin.getStorageProvider();
        UUID a = UUID.randomUUID();
        delegate.setBalanceCents(a, "Alpha", true, 10_000L, null);

        AtomicInteger baltopQueries = new AtomicInteger(0);
        StorageProvider countingStorage = (StorageProvider) Proxy.newProxyInstance(
                StorageProvider.class.getClassLoader(),
                new Class<?>[]{StorageProvider.class},
                (proxy, method, args) -> {
                    if ("getTopBalances".equals(method.getName())) {
                        baltopQueries.incrementAndGet();
                    }
                    return method.invoke(delegate, args);
                }
        );

        EconomyService service = new EconomyService(countingStorage, plugin.getConfigManager());
        var cfg = plugin.getConfigManager().current();

        service.getTopBalancesForPlaceholders(cfg);
        assertEquals(1, baltopQueries.get());

        // Ordinary deposit does NOT invalidate TTL-based leaderboard snapshot
        service.depositCents(a, "Alpha", true, 500L, null, false);
        service.getTopBalancesForPlaceholders(cfg);
        assertEquals(1, baltopQueries.get(),
                "Ordinary balance writes should not cause leaderboard cache stampedes within TTL");

        // Explicit toggleHidden DOES invalidate leaderboard immediately
        service.toggleHidden(a, "Alpha");
        service.getTopBalancesForPlaceholders(cfg);
        assertEquals(2, baltopQueries.get());
    }

    @Test
    void placeholderApiAsyncModeStillWorksWhenBalanceAndBaltopTtlAreZero() {
        plugin.getConfig().set("cache.balance-ttl-ms", 0);
        plugin.getConfig().set("baltop.cache-seconds", 0);
        plugin.saveConfig();
        assertTrue(plugin.getConfigManager().reload().success());

        UUID u = UUID.randomUUID();
        EconomyService service = plugin.getEconomyService();
        service.setBalanceCents(u, "ZeroTtlPlayer", true, 4_200L, null);

        // Sync read returns authoritative DB value directly
        assertEquals(4_200L, service.getBalanceCents(u));

        // Async PAPI read must still store and serve real balance (NOT stuck at 0.00!)
        service.getBalanceCentsForPlaceholder(u, Runnable::run);
        assertEquals(4_200L, service.getBalanceCentsForPlaceholder(u, Runnable::run),
                "Async PAPI must populate display cache even when cache.balance-ttl-ms is 0");

        // Sync PAPI baltop with cache-seconds: 0 must fetch fresh data on every call (NOT freeze forever!)
        var cfg = plugin.getConfigManager().current();
        assertEquals("ZeroTtlPlayer", service.getTopBalancesForPlaceholders(cfg).entries().get(0).name());
        service.setBalanceCents(UUID.randomUUID(), "NewLeader", true, 9_900L, null);
        assertEquals("NewLeader", service.getTopBalancesForPlaceholders(cfg).entries().get(0).name(),
                "Baltop with cache-seconds=0 must not freeze on first snapshot");
    }

    @Test
    void reversedCompletionOfOverlappingWritesNeverPublishesStaleBalanceToCache() throws Exception {
        UUID u = UUID.randomUUID();
        StorageProvider delegate = plugin.getStorageProvider();
        delegate.setBalanceCents(u, "Steve", true, 0L, null);

        java.util.concurrent.CountDownLatch w1EnteredStorage = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowW1Commit = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch w2Committed = new java.util.concurrent.CountDownLatch(1);

        StorageProvider delayedStorage = (StorageProvider) Proxy.newProxyInstance(
                StorageProvider.class.getClassLoader(),
                new Class<?>[]{StorageProvider.class},
                (proxy, method, args) -> {
                    if ("setBalanceCents".equals(method.getName())) {
                        w1EnteredStorage.countDown();
                        allowW1Commit.await();
                        return method.invoke(delegate, args);
                    }
                    if ("depositCents".equals(method.getName())) {
                        Object res = method.invoke(delegate, args);
                        w2Committed.countDown();
                        return res;
                    }
                    return method.invoke(delegate, args);
                }
        );

        EconomyService service = new EconomyService(delayedStorage, plugin.getConfigManager());

        // Write 1 starts first (set 100.00) and pauses before committing
        Thread t1 = new Thread(() -> service.setBalanceCents(u, "Steve", true, 10_000L, null));
        t1.start();
        assertTrue(w1EnteredStorage.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // Write 2 starts second (give 10.00) and commits FIRST (DB=10.00)
        Thread t2 = new Thread(() -> service.depositCents(u, "Steve", true, 1_000L, null, false));
        t2.start();
        assertTrue(w2Committed.await(5, java.util.concurrent.TimeUnit.SECONDS));
        t2.join(5000L);

        // Now Write 1 commits SECOND (DB=100.00) -> cache MUST NOT retain stale 10.00!
        allowW1Commit.countDown();
        t1.join(5000L);

        assertEquals(10_000L, delegate.getBalanceCents(u));
        assertEquals(10_000L, service.getBalanceCents(u),
                "Cache must return authoritative DB balance 100.00 after reversed overlapping writes (never stale 10.00)");
    }

    @Test
    void readStartingDuringPendingWriteCannotOverwriteCompletedWrite() throws Exception {
        UUID u = UUID.randomUUID();
        StorageProvider delegate = plugin.getStorageProvider();
        delegate.setBalanceCents(u, "Alex", true, 0L, null);

        java.util.concurrent.CountDownLatch writeInFlight = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch readCapturedOld = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch writeFinished = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean delayFirstRead = new java.util.concurrent.atomic.AtomicBoolean(true);

        StorageProvider delayedStorage = (StorageProvider) Proxy.newProxyInstance(
                StorageProvider.class.getClassLoader(),
                new Class<?>[]{StorageProvider.class},
                (proxy, method, args) -> {
                    if ("setBalanceCents".equals(method.getName())) {
                        writeInFlight.countDown();
                        readCapturedOld.await();
                        return method.invoke(delegate, args);
                    }
                    if ("getBalanceCents".equals(method.getName()) && delayFirstRead.compareAndSet(true, false)) {
                        long oldVal = (Long) method.invoke(delegate, args); // reads 0
                        readCapturedOld.countDown();
                        writeFinished.await();
                        return oldVal;
                    }
                    return method.invoke(delegate, args);
                }
        );

        EconomyService service = new EconomyService(delayedStorage, plugin.getConfigManager());

        // Write begins (inFlightWrites == 1), pauses until reader captures old 0
        Thread writer = new Thread(() -> {
            service.setBalanceCents(u, "Alex", true, 10_000L, null);
            writeFinished.countDown();
        });
        writer.start();
        assertTrue(writeInFlight.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // Reader starts WHILE write is pending, reads old 0, waits until write publishes 100, then tries to cache 0
        Thread reader = new Thread(() -> service.getBalanceCents(u));
        reader.start();
        writer.join(5000L);
        reader.join(5000L);

        assertEquals(10_000L, service.getBalanceCents(u),
                "Read that started during a pending write must NEVER publish stale 0 over completed write 100");
    }

    @Test
    void zeroTtlDoesNotAccumulateBalanceCacheTombstones() {
        plugin.getConfig().set("cache.balance-ttl-ms", 0);
        plugin.saveConfig();
        assertTrue(plugin.getConfigManager().reload().success());

        EconomyService service = plugin.getEconomyService();
        for (int i = 0; i < 50; i++) {
            service.setBalanceCents(UUID.randomUUID(), "ZeroTtl_" + i, true, 100L, null);
        }
        assertEquals(0, service.balanceCacheSize(),
                "Completed writes with cache.balance-ttl-ms=0 must not retain tombstone entries");
    }

    @Test
    void maintenanceModeBlocksAllLocalMutationsAndDrainsInFlightWrite() throws Exception {
        UUID u = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        StorageProvider delegate = plugin.getStorageProvider();
        delegate.setBalanceCents(u, "MaintUser", true, 5_000L, null);

        java.util.concurrent.CountDownLatch writeStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowWriteFinish = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean delayDeposit = new java.util.concurrent.atomic.AtomicBoolean(true);

        StorageProvider delayedStorage = (StorageProvider) Proxy.newProxyInstance(
                StorageProvider.class.getClassLoader(),
                new Class<?>[]{StorageProvider.class},
                (proxy, method, args) -> {
                    if ("depositCents".equals(method.getName()) && delayDeposit.compareAndSet(true, false)) {
                        writeStarted.countDown();
                        allowWriteFinish.await();
                    }
                    return method.invoke(delegate, args);
                }
        );

        EconomyService service = new EconomyService(delayedStorage, plugin.getConfigManager());

        // Start a write, then enter maintenance+drain on another thread -> drain must wait for write!
        Thread writer = new Thread(() -> service.depositCents(u, "MaintUser", true, 1_000L, null, false));
        writer.start();
        assertTrue(writeStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));

        java.util.concurrent.atomic.AtomicBoolean drained = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread drainer = new Thread(() -> drained.set(service.enterMaintenanceAndDrain(5000L)));
        drainer.start();
        Thread.sleep(60L);
        assertFalse(drained.get(), "enterMaintenanceAndDrain must wait while local write is still in flight");

        allowWriteFinish.countDown();
        writer.join(5000L);
        drainer.join(5000L);
        assertTrue(drained.get(), "enterMaintenanceAndDrain should succeed once in-flight write finishes");

        // All local mutations must now be blocked/skipped cleanly!
        assertEquals(StorageProvider.FailureReason.MAINTENANCE_MODE,
                service.depositCents(u, "MaintUser", true, 100L, null, false).failureCode());
        assertEquals(StorageProvider.FailureReason.MAINTENANCE_MODE,
                service.tryWithdrawCents(u, 100L, null, false).failureCode());
        assertEquals(StorageProvider.FailureReason.MAINTENANCE_MODE,
                service.transferCents(u, "MaintUser", u2, "Other", true, 100L, false, false, null).failureCode());
        assertFalse(service.createAccountIfAbsent(u2, "Other", true));
        service.syncPlayerNameOnJoin(u2, "JoinDuringMaint");
        assertFalse(delegate.hasAccount(u2), "syncPlayerNameOnJoin must not create accounts during maintenance");
        assertThrows(EconomyService.MaintenanceModeException.class, () -> service.toggleHidden(u, "MaintUser"));
        assertThrows(EconomyService.MaintenanceModeException.class, () -> service.togglePayEnabled(u, "MaintUser"));
        assertThrows(EconomyService.MaintenanceModeException.class, () -> service.setPayEnabled(u, "MaintUser", false));
        assertTrue(service.claimPendingNotifications(u).isEmpty());
        assertEquals(0, service.pruneExpiredAuditLogs());

        service.setMaintenanceMode(false);
    }
}
