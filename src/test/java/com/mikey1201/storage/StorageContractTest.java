package com.mikey1201.storage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.mikey1201.storage.StorageProvider.AccountRecord;
import com.mikey1201.storage.StorageProvider.AuditPage;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.BalanceEntry;
import com.mikey1201.storage.StorageProvider.BaltopPage;
import com.mikey1201.storage.StorageProvider.FailureReason;
import com.mikey1201.storage.StorageProvider.MutationResult;
import com.mikey1201.storage.StorageProvider.PendingNotification;
import com.mikey1201.storage.StorageProvider.TransferResult;
import com.mikey1201.utils.MoneyMath;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive storage contract & concurrency torture suite executed identically
 * against BOTH {@link SqliteStorage} and real {@link MysqlStorage} (MariaDB).
 */
public abstract class StorageContractTest {

    protected abstract StorageProvider storage();

    @Test
    void basicCrudAndExactCentMath() {
        UUID u = UUID.randomUUID();
        assertFalse(storage().hasAccount(u));
        assertEquals(0L, storage().getBalanceCents(u));
        assertTrue(storage().createAccountIfAbsent(u, "Alice", true));
        assertFalse(storage().createAccountIfAbsent(u, "Alice", true), "second create must return false");
        assertTrue(storage().hasAccount(u));

        MutationResult dep1 = storage().depositCents(u, "Alice", true, 10L, new AuditSpec("TEST_DEP", null, "Test", null));
        assertTrue(dep1.success());
        assertEquals(10L, dep1.balanceAfterCents());

        MutationResult dep2 = storage().depositCents(u, "Alice", true, 20L, null);
        assertTrue(dep2.success());
        assertEquals(30L, dep2.balanceAfterCents());
        assertEquals(30L, storage().getBalanceCents(u));

        MutationResult wd = storage().tryWithdrawCents(u, 30L, new AuditSpec("TEST_WD", null, "Test", null));
        assertTrue(wd.success());
        assertEquals(0L, wd.balanceAfterCents());

        MutationResult fail = storage().tryWithdrawCents(u, 1L, new AuditSpec("TEST_WD", null, "Test", null));
        assertFalse(fail.success());
        assertEquals(0L, storage().getBalanceCents(u));
    }

    @Test
    void syncPlayerNameOnJoinNeverOverwritesBalanceOrFlags() {
        UUID u = UUID.randomUUID();
        storage().depositCents(u, "OldName", true, 50000L, null);
        assertTrue(storage().toggleHidden(u, "OldName"));
        assertFalse(storage().togglePayEnabled(u, "OldName"));

        storage().syncPlayerNameOnJoin(u, "NewName");

        AccountRecord rec = storage().getAccount(u).orElseThrow();
        assertEquals("NewName", rec.name());
        assertEquals(50000L, rec.balanceCents(), "join sync must NEVER overwrite balance");
        assertTrue(rec.hidden(), "join sync must NEVER overwrite hidden flag");
        assertFalse(rec.payEnabled(), "join sync must NEVER overwrite pay_enabled flag");
        assertTrue(rec.isPlayer());
        assertTrue(storage().findAccountByName("newname").isPresent());
        assertTrue(storage().findAccountByName("OldName").isEmpty());
    }

    @Test
    void sqlInjectionEmojiAndLongTownyNamesAreSafe() {
        String[] nastyNames = {
                "O'Brien'; DROP TABLE players;--",
                "town:SuperLongTownyNationAccountNameOverSixteenChars_12345",
                "Emoji\uD83D\uDC8EPlayer",
                "Percent%And_Under"
        };
        for (String name : nastyNames) {
            UUID u = UUID.randomUUID();
            assertTrue(storage().createAccountIfAbsent(u, name, false));
            MutationResult dep = storage().depositCents(u, name, false, 1234L,
                    new AuditSpec("TOWN_DEP", null, name, "note'with;quotes"));
            assertTrue(dep.success());

            Optional<AccountRecord> found = storage().findAccountByName(name);
            assertTrue(found.isPresent(), "Should find exact account: " + name);
            assertEquals(u, found.get().uuid());
            assertEquals(1234L, found.get().balanceCents());
        }
        // Table still intact!
        assertTrue(storage().getTopBalances(1, 20, false, false).totalAccounts() >= nastyNames.length);
    }

    @Test
    void overflowIsRejectedCleanlyInDepositAndTransfer() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        storage().setBalanceCents(a, "A", true, MoneyMath.MAX_BALANCE_CENTS, null);
        storage().setBalanceCents(b, "B", true, 100L, null);

        MutationResult ov = storage().depositCents(a, "A", true, 1L, null);
        assertFalse(ov.success());
        assertEquals(MoneyMath.MAX_BALANCE_CENTS, storage().getBalanceCents(a));

        TransferResult tov = storage().transferCents(b, "B", a, "A", true, 10L, false, false, null);
        assertFalse(tov.success());
        assertEquals(FailureReason.BALANCE_OVERFLOW, tov.failureCode());
        assertEquals(100L, storage().getBalanceCents(b), "sender balance must not change on recipient overflow");
        assertEquals(MoneyMath.MAX_BALANCE_CENTS, storage().getBalanceCents(a));
    }

    @Test
    void concurrentWithdrawalsCannotDoubleSpend() throws Exception {
        UUID u = UUID.randomUUID();
        storage().setBalanceCents(u, "Rich", true, 10_000L, null); // 100.00

        int threads = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return storage().tryWithdrawCents(u, 1_000L, new AuditSpec("RACE_WD", u, "Rich", null)).success();
            }));
        }
        start.countDown();
        int successes = 0;
        for (Future<Boolean> f : futures) {
            if (f.get()) successes++;
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));

        assertEquals(10, successes, "exactly 10 of 40 withdrawals must succeed");
        assertEquals(0L, storage().getBalanceCents(u));
        assertEquals(10, storage().getAuditLogs(u, 1, 50).totalEntries(),
                "audit log must record only the 10 successful withdrawals");
    }

    @Test
    void concurrentDepositsNeverLoseUpdates() throws Exception {
        UUID u = UUID.randomUUID();
        storage().createAccountIfAbsent(u, "Saver", true);

        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return storage().depositCents(u, "Saver", true, 500L, null).success();
            }));
        }
        start.countDown();
        for (Future<Boolean> f : futures) {
            assertTrue(f.get());
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));

        assertEquals(30L * 500L, storage().getBalanceCents(u));
    }

    @Test
    void concurrentBidirectionalTransfersConserveTotalWithoutDeadlock() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        storage().setBalanceCents(a, "Alice", true, 100_000L, null);
        storage().setBalanceCents(b, "Bob", true, 100_000L, null);

        int rounds = 60;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            final boolean aToB = (i % 2 == 0);
            futures.add(pool.submit(() -> {
                start.await();
                if (aToB) {
                    storage().transferCents(a, "Alice", b, "Bob", true, 100L, false, false,
                            new AuditSpec("PAY", a, "Alice", null));
                } else {
                    storage().transferCents(b, "Bob", a, "Alice", true, 100L, false, false,
                            new AuditSpec("PAY", b, "Bob", null));
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<Void> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));

        long total = storage().getBalanceCents(a) + storage().getBalanceCents(b);
        assertEquals(200_000L, total, "total supply must be strictly conserved across concurrent A<->B transfers");
        assertTrue(storage().getBalanceCents(a) >= 0L);
        assertTrue(storage().getBalanceCents(b) >= 0L);
    }

    @Test
    void pendingNotificationsAreClaimedExactlyOnceUnderConcurrency() throws Exception {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        storage().setBalanceCents(sender, "Sender", true, 50_000L, null);
        storage().createAccountIfAbsent(recipient, "Recipient", true);

        TransferResult tr = storage().transferCents(sender, "Sender", recipient, "Recipient", true,
                2500L, false, true, null);
        assertTrue(tr.success());

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger claimedTotal = new AtomicInteger(0);
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                List<PendingNotification> list = storage().claimPendingNotifications(recipient);
                claimedTotal.addAndGet(list.size());
                return null;
            }));
        }
        start.countDown();
        for (Future<Void> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(1, claimedTotal.get(), "pending notification must be claimed exactly once across concurrent joins");
        assertTrue(storage().claimPendingNotifications(recipient).isEmpty(), "second claim must be empty");
    }

    @Test
    void baltopPaginationTieBreakerHiddenAndTownyFiltersAreExact() {
        // Seed 12 players with identical balances + 1 hidden rich player + 1 Towny non-player account
        UUID hiddenRich = UUID.randomUUID();
        storage().setBalanceCents(hiddenRich, "HiddenAdmin", true, 999_900L, null);
        storage().toggleHidden(hiddenRich, "HiddenAdmin");

        UUID town = UUID.randomUUID();
        storage().setBalanceCents(town, "town:Capital", false, 500_000L, null);

        Set<UUID> tiedIds = new HashSet<>();
        for (int i = 0; i < 12; i++) {
            UUID u = UUID.randomUUID();
            tiedIds.add(u);
            storage().setBalanceCents(u, "Tied_" + i, true, 10_000L, null);
        }

        // Excluding non-player accounts: 12 visible players across 2 pages of size 10
        BaltopPage p1 = storage().getTopBalances(1, 10, true, false);
        BaltopPage p2 = storage().getTopBalances(2, 10, true, false);
        assertEquals(12, p1.totalAccounts());
        assertEquals(2, p1.totalPages());
        assertEquals(10, p1.entries().size());
        assertEquals(2, p2.entries().size());
        assertEquals(120_000L, p1.totalCirculationCents());

        Set<UUID> seen = new HashSet<>();
        for (BalanceEntry e : p1.entries()) {
            assertNotEquals(hiddenRich, e.uuid());
            assertNotEquals(town, e.uuid());
            assertTrue(seen.add(e.uuid()), "Page 1 duplicate UUID");
        }
        for (BalanceEntry e : p2.entries()) {
            assertTrue(seen.add(e.uuid()), "Duplicate across page boundary (tie-breaker failed!)");
        }
        assertEquals(tiedIds, seen);

        // Including non-player accounts: Towny account ranks #1
        BaltopPage withTown = storage().getTopBalances(1, 10, false, false);
        assertEquals(town, withTown.entries().get(0).uuid());
        assertEquals(-1, storage().getPlayerRank(hiddenRich, false, false));
        assertEquals(1, storage().getPlayerRank(town, false, false));
        assertEquals(-1, storage().getPlayerRank(town, true, false));

        // Page past the end returns empty safely
        BaltopPage pastEnd = storage().getTopBalances(99, 10, true, false);
        assertTrue(pastEnd.entries().isEmpty());
    }

    @Test
    void auditLogPaginationAndBoundedPruning() throws Exception {
        UUID u = UUID.randomUUID();
        for (int i = 0; i < 15; i++) {
            storage().depositCents(u, "Logger", true, 100L, new AuditSpec("ECO_GIVE", null, "Console", "r" + i));
        }
        AuditPage p1 = storage().getAuditLogs(u, 1, 10);
        AuditPage p2 = storage().getAuditLogs(u, 2, 10);
        assertEquals(15, p1.totalEntries());
        assertEquals(2, p1.totalPages());
        assertEquals(10, p1.entries().size());
        assertEquals(5, p2.entries().size());
        // Newest first (id DESC)
        assertTrue(p1.entries().get(0).id() > p1.entries().get(9).id());
        assertTrue(p1.entries().get(9).id() > p2.entries().get(0).id());

        // Bounded batch prune with future cutoff deletes at most batchSize rows
        int deleted = storage().pruneAuditLogs(System.currentTimeMillis() + 60_000L, 6);
        assertEquals(6, deleted);
        assertEquals(9, storage().getAuditLogs(u, 1, 50).totalEntries());
    }

    @Test
    void atomicPayEnabledEnforcementAndRequeueNotifications() {
        UUID sender = UUID.randomUUID();
        UUID receiver = UUID.randomUUID();
        storage().setBalanceCents(sender, "Sender", true, 10_000L, null);
        storage().createAccountIfAbsent(receiver, "Receiver", true);
        assertFalse(storage().togglePayEnabled(receiver, "Receiver"));

        TransferResult blocked = storage().transferCents(
                sender, "Sender", receiver, "Receiver", true, 1_000L, true, true, null);
        assertFalse(blocked.success());
        assertEquals(FailureReason.PAYMENTS_DISABLED, blocked.failureCode());
        assertEquals(10_000L, storage().getBalanceCents(sender));
        assertEquals(0L, storage().getBalanceCents(receiver));

        // Re-enable, queue notification, claim, requeue, and claim again
        assertTrue(storage().togglePayEnabled(receiver, "Receiver"));
        assertTrue(storage().transferCents(
                sender, "Sender", receiver, "Receiver", true, 1_000L, true, true, null).success());
        List<PendingNotification> first = storage().claimPendingNotifications(receiver);
        assertEquals(1, first.size());
        assertTrue(storage().claimPendingNotifications(receiver).isEmpty());

        storage().requeuePendingNotifications(first);
        List<PendingNotification> second = storage().claimPendingNotifications(receiver);
        assertEquals(1, second.size());
        assertEquals(1_000L, second.get(0).amountCents());
    }

    @Test
    void usernameReassignmentResolvesMostRecentJoinOwnerDespiteOldAccountBalanceActivity() throws Exception {
        UUID oldOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();

        storage().syncPlayerNameOnJoin(oldOwner, "SharedName");
        Thread.sleep(15);
        storage().syncPlayerNameOnJoin(newOwner, "SharedName");
        Thread.sleep(15);
        // Balance mutation on oldOwner updates updated_at, NOT name_updated_at!
        storage().depositCents(oldOwner, "SharedName", true, 50_000L, null);

        AccountRecord resolved = storage().findAccountByName("SharedName").orElseThrow();
        assertEquals(newOwner, resolved.uuid(),
                "Reassigned username must resolve to the newest join owner even after balance activity on the old account");
    }

    @Test
    void randomizedConcurrentAccountingStrictlyConservesTotalMoneySupply() throws Exception {
        int accountCount = 8;
        UUID[] accounts = new UUID[accountCount];
        long initialPerAccount = 50_000L;
        for (int i = 0; i < accountCount; i++) {
            accounts[i] = UUID.randomUUID();
            storage().setBalanceCents(accounts[i], "Fuzz_" + i, true, initialPerAccount, null);
        }

        AtomicLong netExternalDelta = new AtomicLong(0L);
        int threads = 8;
        int opsPerThread = 75;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final long seed = 1337L + t;
            futures.add(pool.submit(() -> {
                Random rng = new Random(seed);
                start.await();
                for (int op = 0; op < opsPerThread; op++) {
                    int action = rng.nextInt(3);
                    int idxA = rng.nextInt(accountCount);
                    long amt = (rng.nextInt(500) + 1) * 10L;
                    if (action == 0) {
                        if (storage().depositCents(accounts[idxA], "Fuzz_" + idxA, true, amt, null).success()) {
                            netExternalDelta.addAndGet(amt);
                        }
                    } else if (action == 1) {
                        if (storage().tryWithdrawCents(accounts[idxA], amt, null).success()) {
                            netExternalDelta.addAndGet(-amt);
                        }
                    } else {
                        int idxB = (idxA + 1 + rng.nextInt(accountCount - 1)) % accountCount;
                        storage().transferCents(accounts[idxA], "Fuzz_" + idxA,
                                accounts[idxB], "Fuzz_" + idxB, true, amt, false, false, null);
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<Void> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));

        long actualTotal = 0L;
        for (UUID u : accounts) {
            long bal = storage().getBalanceCents(u);
            assertTrue(bal >= 0L, "Balance must never go negative");
            actualTotal += bal;
        }
        long expectedTotal = (long) accountCount * initialPerAccount + netExternalDelta.get();
        assertEquals(expectedTotal, actualTotal,
                "Total money supply must match initial + net deposits - net withdrawals exactly");
    }

    @Test
    void setPayEnabledIsAtomicAndIdempotentForNewAndExistingAccounts() {
        UUID fresh = UUID.randomUUID();
        assertTrue(storage().isPayEnabled(fresh), "Default pay_enabled should be true for absent account");

        // Explicit off on brand-new account creates row with pay_enabled=false
        assertFalse(storage().setPayEnabled(fresh, "FreshPayToggle", false));
        assertFalse(storage().isPayEnabled(fresh));

        // Repeated explicit off stays false (idempotent across servers)
        assertFalse(storage().setPayEnabled(fresh, "FreshPayToggle", false));
        assertFalse(storage().isPayEnabled(fresh));

        // Explicit on flips back to true and stays true
        assertTrue(storage().setPayEnabled(fresh, "FreshPayToggle", true));
        assertTrue(storage().isPayEnabled(fresh));
        assertTrue(storage().setPayEnabled(fresh, "FreshPayToggle", true));
        assertTrue(storage().isPayEnabled(fresh));
    }
}
