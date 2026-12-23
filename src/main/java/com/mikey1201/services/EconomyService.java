package com.mikey1201.services;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.storage.StorageProvider;
import com.mikey1201.storage.StorageProvider.AccountRecord;
import com.mikey1201.storage.StorageProvider.AuditPage;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.BaltopPage;
import com.mikey1201.storage.StorageProvider.FailureReason;
import com.mikey1201.storage.StorageProvider.MutationResult;
import com.mikey1201.storage.StorageProvider.PendingNotification;
import com.mikey1201.storage.StorageProvider.TransferResult;

/**
 * Unified economy service layer shared by all commands, Vault, PlaceholderAPI,
 * and listeners.
 *
 * Financial mutations ALWAYS execute atomically in {@link StorageProvider}.
 * Display caches ({@code balanceCache}, {@code baltopCache}, {@code rankCache})
 * remain cleanly decoupled from authoritative storage transactions:
 * - {@code balanceCache} tracks per-UUID {@code inFlightWrites} and advances a
 *   monotonic {@code generation} on BOTH write start and write completion.
 *   Overlapping writes never publish stale values (leaving the slot invalidated
 *   for a fresh DB read), overlapping reads cannot overwrite newer writes, and
 *   completed writes remove zero-TTL entries so tombstones never accumulate.
 * - {@code baltopCache} and {@code rankCache} honor {@code baltop.cache-seconds}
 *   and only force-invalidate on {@code /baltop toggle}, player rename,
 *   {@code /de reload}, or migration.
 * - Maintenance mode uses a lock-free entry barrier + drain so local migrations
 *   freeze and drain all local storage mutations cleanly.
 */
public class EconomyService {

    private static final int PLAYER_LOCK_STRIPES = 64;
    private static final int MAX_BALANCE_CACHE_ENTRIES = 10_000;
    private static final int PLACEHOLDER_BALTOP_SIZE = 100;

    /**
     * Thrown by boolean-returning mutators ({@code toggleHidden}, {@code togglePayEnabled},
     * {@code setPayEnabled}) when maintenance mode is active.
     */
    public static final class MaintenanceModeException extends DatabaseException {
        public MaintenanceModeException() {
            super("Economy is currently in maintenance mode.", null, false);
        }
    }

    private final StorageProvider storage;
    private final ConfigManager configManager;

    // Local maintenance-mode barrier: blocks new mutations and drains in-flight ones
    private final AtomicBoolean maintenanceMode = new AtomicBoolean(false);
    private final AtomicInteger activeMutations = new AtomicInteger(0);
    private final Object mutationDrainMonitor = new Object();

    private final ConcurrentHashMap<UUID, BalanceSlot> balanceCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BaltopCacheKey, CachedBaltop> baltopCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RankCacheKey, CachedRank> rankCache = new ConcurrentHashMap<>();

    // In-flight dedupe sets for non-blocking PlaceholderAPI async refreshes
    private final Set<UUID> refreshingBalances = ConcurrentHashMap.newKeySet();
    private final Set<BaltopCacheKey> refreshingBaltop = ConcurrentHashMap.newKeySet();
    private final Set<RankCacheKey> refreshingRanks = ConcurrentHashMap.newKeySet();

    private final ReentrantLock[] playerLocks = new ReentrantLock[PLAYER_LOCK_STRIPES];

    /**
     * Per-UUID balance cache slot tracking active writes and monotonic generation.
     * Both write start and write end bump {@code generation}; a write only publishes
     * when {@code inFlightWrites == 0} and no other write overlapped it.
     */
    private record BalanceSlot(
            long generation,
            int inFlightWrites,
            boolean hasValue,
            long balanceCents,
            long cachedAtMs
    ) {
    }

    private record BaltopCacheKey(int page, int pageSize, boolean excludeNonPlayer, boolean excludeZero) {
    }

    private record CachedBaltop(BaltopPage page, long cachedAtMs) {
    }

    private record RankCacheKey(UUID uuid, boolean excludeNonPlayer, boolean excludeZero) {
    }

    private record CachedRank(int rank, long cachedAtMs) {
    }

    public EconomyService(StorageProvider storage, ConfigManager configManager) {
        this.storage = storage;
        this.configManager = configManager;
        for (int i = 0; i < PLAYER_LOCK_STRIPES; i++) {
            playerLocks[i] = new ReentrantLock();
        }
    }

    public StorageProvider storage() {
        return storage;
    }

    public EconomyConfig config() {
        return configManager.current();
    }

    public boolean isMaintenanceMode() {
        return maintenanceMode.get();
    }

    public void setMaintenanceMode(boolean active) {
        maintenanceMode.set(active);
    }

    /**
     * Enters maintenance mode (blocking all new local storage mutations) and waits
     * up to {@code timeoutMs} for any already-started local mutations to finish.
     *
     * @return {@code true} if maintenance mode is active with zero in-flight local mutations,
     *         {@code false} if in-flight mutations did not drain in time (maintenance mode is reverted)
     */
    public boolean enterMaintenanceAndDrain(long timeoutMs) {
        maintenanceMode.set(true);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        synchronized (mutationDrainMonitor) {
            while (activeMutations.get() > 0) {
                long remainingNs = deadline - System.nanoTime();
                if (remainingNs <= 0L) {
                    maintenanceMode.set(false);
                    return false;
                }
                long ms = remainingNs / 1_000_000L;
                int ns = (int) (remainingNs % 1_000_000L);
                try {
                    mutationDrainMonitor.wait(ms, ns);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    maintenanceMode.set(false);
                    return false;
                }
            }
            return true;
        }
    }

    private boolean tryEnterLocalMutation() {
        if (maintenanceMode.get()) {
            return false;
        }
        activeMutations.incrementAndGet();
        if (maintenanceMode.get()) {
            exitLocalMutation();
            return false;
        }
        return true;
    }

    private void exitLocalMutation() {
        if (activeMutations.decrementAndGet() == 0) {
            synchronized (mutationDrainMonitor) {
                mutationDrainMonitor.notifyAll();
            }
        }
    }

    /**
     * Validates that an account identifier is non-blank and fits within the
     * storage column limit ({@value StorageProvider#MAX_ACCOUNT_NAME_LENGTH} chars).
     */
    public static boolean isValidAccountName(String name) {
        return name != null && !name.isBlank() && name.length() <= StorageProvider.MAX_ACCOUNT_NAME_LENGTH;
    }

    /**
     * Generates a deterministic, case-normalized synthetic UUID for Vault non-player
     * accounts (such as Towny towns and nations) so concurrent case-variant calls
     * always map to the same account row and never collide with real player UUIDs.
     */
    public static UUID nonPlayerUuid(String exactName) {
        String normalized = exactName.toLowerCase(Locale.ROOT);
        return UUID.nameUUIDFromBytes(("diamondeconomy:nonplayer:" + normalized).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Serializes physical banking operations (deposit/withdraw) per player UUID.
     */
    public <T> T withPlayerLock(UUID uuid, Supplier<T> action) {
        ReentrantLock lock = playerLocks[Math.floorMod(uuid.hashCode(), PLAYER_LOCK_STRIPES)];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public void invalidateAllCaches() {
        balanceCache.clear();
        baltopCache.clear();
        rankCache.clear();
    }

    public void invalidateBalanceCache(UUID uuid) {
        if (uuid == null) {
            return;
        }
        boolean cacheEnabled = config().balanceCacheTtlMs() > 0L;
        balanceCache.compute(uuid, (k, prev) -> {
            if (prev == null) {
                return null;
            }
            long nextGen = prev.generation + 1L;
            if (!cacheEnabled && prev.inFlightWrites == 0) {
                return null;
            }
            return new BalanceSlot(nextGen, prev.inFlightWrites, false, 0L, 0L);
        });
    }

    public void invalidateLeaderboardCaches() {
        baltopCache.clear();
        rankCache.clear();
    }

    public boolean hasAccount(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        return storage.hasAccount(uuid);
    }

    public boolean createAccountIfAbsent(UUID uuid, String name, boolean isPlayer) {
        if (uuid == null || !tryEnterLocalMutation()) {
            return false;
        }
        long writeGen = beginWrite(uuid);
        boolean created = false;
        try {
            created = storage.createAccountIfAbsent(uuid, name, isPlayer);
            return created;
        } finally {
            endWrite(uuid, created, 0L, writeGen);
            exitLocalMutation();
        }
    }

    /**
     * Creates a non-player Vault account (e.g. Towny town/nation) by exact name.
     * Rejects blank names and names exceeding {@value StorageProvider#MAX_ACCOUNT_NAME_LENGTH}
     * characters rather than silently truncating financial identifiers.
     */
    public boolean createNonPlayerAccount(String exactName) {
        if (!isValidAccountName(exactName) || !tryEnterLocalMutation()) {
            return false;
        }
        UUID uuid = null;
        long writeGen = 0L;
        boolean created = false;
        try {
            if (storage.findAccountByName(exactName).isPresent()) {
                return false;
            }
            uuid = nonPlayerUuid(exactName);
            writeGen = beginWrite(uuid);
            created = storage.createAccountIfAbsent(uuid, exactName, false);
            return created;
        } finally {
            if (uuid != null) {
                endWrite(uuid, created, 0L, writeGen);
            }
            exitLocalMutation();
        }
    }

    public void syncPlayerNameOnJoin(UUID uuid, String name) {
        if (uuid == null || name == null || name.isBlank() || !tryEnterLocalMutation()) {
            return;
        }
        try {
            boolean nameChanged = storage.syncPlayerNameOnJoin(uuid, name);
            invalidateBalanceCache(uuid);
            if (nameChanged) {
                invalidateLeaderboardCaches();
            }
        } finally {
            exitLocalMutation();
        }
    }

    /**
     * Reads balance in cents using the short-TTL display cache.
     */
    public long getBalanceCents(UUID uuid) {
        if (uuid == null) {
            return 0L;
        }
        long ttlMs = config().balanceCacheTtlMs();
        if (ttlMs > 0L) {
            BalanceSlot slot = balanceCache.get(uuid);
            if (slot != null && slot.inFlightWrites == 0 && slot.hasValue
                    && (System.currentTimeMillis() - slot.cachedAtMs) <= ttlMs) {
                return slot.balanceCents;
            }
        }
        long readGen = captureReadGeneration(uuid);
        long fresh = storage.getBalanceCents(uuid);
        if (ttlMs > 0L) {
            finishReadCache(uuid, fresh, readGen, false);
        }
        return fresh;
    }

    /**
     * Non-blocking balance read for PlaceholderAPI when an async refresh executor is provided:
     * returns the cached value immediately and triggers a deduplicated async refresh when
     * missing or expired so scoreboards/TAB never stall the server thread on MySQL.
     */
    public long getBalanceCentsForPlaceholder(UUID uuid, Executor asyncRefresherOrNull) {
        if (uuid == null) {
            return 0L;
        }
        if (asyncRefresherOrNull == null) {
            return getBalanceCents(uuid);
        }
        long effectiveTtlMs = Math.max(1000L, config().balanceCacheTtlMs());
        BalanceSlot slot = balanceCache.get(uuid);
        long now = System.currentTimeMillis();
        boolean valid = slot != null && slot.inFlightWrites == 0 && slot.hasValue
                && (now - slot.cachedAtMs) <= effectiveTtlMs;
        if (valid) {
            return slot.balanceCents;
        }
        if (refreshingBalances.add(uuid)) {
            try {
                asyncRefresherOrNull.execute(() -> {
                    try {
                        long readGen = captureReadGeneration(uuid);
                        long fresh = storage.getBalanceCents(uuid);
                        finishReadCache(uuid, fresh, readGen, true);
                    } catch (DatabaseException ignored) {
                    } finally {
                        refreshingBalances.remove(uuid);
                    }
                });
            } catch (RuntimeException rejected) {
                refreshingBalances.remove(uuid);
            }
        }
        return (slot != null && slot.hasValue) ? slot.balanceCents : 0L;
    }

    /**
     * Reads balance directly from storage, bypassing the display cache while still
     * updating the cache atomically if no concurrent write occurred.
     */
    public long getBalanceCentsFresh(UUID uuid) {
        if (uuid == null) {
            return 0L;
        }
        long readGen = captureReadGeneration(uuid);
        long fresh = storage.getBalanceCents(uuid);
        if (config().balanceCacheTtlMs() > 0L) {
            finishReadCache(uuid, fresh, readGen, false);
        }
        return fresh;
    }

    public Optional<AccountRecord> getAccount(UUID uuid) {
        if (uuid == null) {
            return Optional.empty();
        }
        return storage.getAccount(uuid);
    }

    public Optional<AccountRecord> findAccountByName(String exactName) {
        if (!isValidAccountName(exactName)) {
            return Optional.empty();
        }
        return storage.findAccountByName(exactName);
    }

    public MutationResult depositCents(
            UUID uuid,
            String nameIfCreated,
            boolean isPlayerIfCreated,
            long amountCents,
            AuditSpec audit,
            boolean isVaultSource
    ) {
        if (!tryEnterLocalMutation()) {
            return MutationResult.fail(FailureReason.MAINTENANCE_MODE, "Economy migration is in progress.", 0L);
        }
        AuditSpec effectiveAudit = filterAudit(audit, isVaultSource);
        long writeGen = beginWrite(uuid);
        boolean ok = false;
        long after = 0L;
        try {
            MutationResult res = storage.depositCents(uuid, nameIfCreated, isPlayerIfCreated, amountCents, effectiveAudit);
            ok = res.success();
            after = res.balanceAfterCents();
            return res;
        } finally {
            endWrite(uuid, ok, after, writeGen);
            exitLocalMutation();
        }
    }

    public MutationResult tryWithdrawCents(
            UUID uuid,
            long amountCents,
            AuditSpec audit,
            boolean isVaultSource
    ) {
        if (!tryEnterLocalMutation()) {
            return MutationResult.fail(FailureReason.MAINTENANCE_MODE, "Economy migration is in progress.", 0L);
        }
        AuditSpec effectiveAudit = filterAudit(audit, isVaultSource);
        long writeGen = beginWrite(uuid);
        boolean ok = false;
        long after = 0L;
        try {
            MutationResult res = storage.tryWithdrawCents(uuid, amountCents, effectiveAudit);
            ok = res.success();
            after = res.balanceAfterCents();
            return res;
        } finally {
            endWrite(uuid, ok, after, writeGen);
            exitLocalMutation();
        }
    }

    public MutationResult setBalanceCents(
            UUID uuid,
            String nameIfCreated,
            boolean isPlayerIfCreated,
            long newBalanceCents,
            AuditSpec audit
    ) {
        if (!tryEnterLocalMutation()) {
            return MutationResult.fail(FailureReason.MAINTENANCE_MODE, "Economy migration is in progress.", 0L);
        }
        AuditSpec effectiveAudit = filterAudit(audit, false);
        long writeGen = beginWrite(uuid);
        boolean ok = false;
        long after = 0L;
        try {
            MutationResult res = storage.setBalanceCents(uuid, nameIfCreated, isPlayerIfCreated, newBalanceCents, effectiveAudit);
            ok = res.success();
            after = res.balanceAfterCents();
            return res;
        } finally {
            endWrite(uuid, ok, after, writeGen);
            exitLocalMutation();
        }
    }

    public TransferResult transferCents(
            UUID fromUuid,
            String fromName,
            UUID toUuid,
            String toName,
            boolean toIsPlayer,
            long amountCents,
            boolean enforcePayEnabled,
            boolean queueOfflineNotification,
            AuditSpec audit
    ) {
        if (!tryEnterLocalMutation()) {
            return TransferResult.fail(FailureReason.MAINTENANCE_MODE, "Economy migration is in progress.");
        }
        AuditSpec effectiveAudit = filterAudit(audit, false);
        long fromGen = beginWrite(fromUuid);
        long toGen = beginWrite(toUuid);
        boolean ok = false;
        long fromAfter = 0L;
        long toAfter = 0L;
        try {
            TransferResult res = storage.transferCents(
                    fromUuid, fromName, toUuid, toName, toIsPlayer,
                    amountCents, enforcePayEnabled, queueOfflineNotification, effectiveAudit
            );
            ok = res.success();
            fromAfter = res.senderBalanceAfterCents();
            toAfter = res.receiverBalanceAfterCents();
            return res;
        } finally {
            endWrite(fromUuid, ok, fromAfter, fromGen);
            endWrite(toUuid, ok, toAfter, toGen);
            exitLocalMutation();
        }
    }

    public boolean toggleHidden(UUID uuid, String nameIfCreated) {
        if (!tryEnterLocalMutation()) {
            throw new MaintenanceModeException();
        }
        try {
            boolean hidden = storage.toggleHidden(uuid, nameIfCreated);
            invalidateLeaderboardCaches();
            return hidden;
        } finally {
            exitLocalMutation();
        }
    }

    public boolean isHidden(UUID uuid) {
        return uuid != null && storage.isHidden(uuid);
    }

    public boolean togglePayEnabled(UUID uuid, String nameIfCreated) {
        if (!tryEnterLocalMutation()) {
            throw new MaintenanceModeException();
        }
        try {
            return storage.togglePayEnabled(uuid, nameIfCreated);
        } finally {
            exitLocalMutation();
        }
    }

    public boolean setPayEnabled(UUID uuid, String nameIfCreated, boolean enabled) {
        if (!tryEnterLocalMutation()) {
            throw new MaintenanceModeException();
        }
        try {
            return storage.setPayEnabled(uuid, nameIfCreated, enabled);
        } finally {
            exitLocalMutation();
        }
    }

    public boolean isPayEnabled(UUID uuid) {
        return uuid == null || storage.isPayEnabled(uuid);
    }

    public BaltopPage getTopBalances(int page, EconomyConfig cfg) {
        int pageSize = cfg.baltop().pageSize();
        boolean excludeNonPlayer = cfg.baltop().excludeNonPlayerAccounts();
        boolean excludeZero = cfg.baltop().excludeZeroBalances();
        long ttlMs = cfg.baltop().cacheSeconds() * 1000L;

        BaltopCacheKey key = new BaltopCacheKey(page, pageSize, excludeNonPlayer, excludeZero);
        if (ttlMs > 0L) {
            CachedBaltop cached = baltopCache.get(key);
            if (cached != null && (System.currentTimeMillis() - cached.cachedAtMs) <= ttlMs) {
                return cached.page;
            }
        }
        BaltopPage fresh = storage.getTopBalances(page, pageSize, excludeNonPlayer, excludeZero);
        if (ttlMs > 0L && page <= fresh.totalPages()) {
            if (baltopCache.size() > 256) {
                baltopCache.clear();
            }
            baltopCache.put(key, new CachedBaltop(fresh, System.currentTimeMillis()));
        }
        return fresh;
    }

    public BaltopPage getTopBalancesForPlaceholders(EconomyConfig cfg) {
        return getTopBalancesForPlaceholders(cfg, null);
    }

    public BaltopPage getTopBalancesForPlaceholders(EconomyConfig cfg, Executor asyncRefresherOrNull) {
        boolean excludeNonPlayer = cfg.baltop().excludeNonPlayerAccounts();
        boolean excludeZero = cfg.baltop().excludeZeroBalances();
        long ttlMs = cfg.baltop().cacheSeconds() * 1000L;

        BaltopCacheKey key = new BaltopCacheKey(1, PLACEHOLDER_BALTOP_SIZE, excludeNonPlayer, excludeZero);
        CachedBaltop cached = baltopCache.get(key);
        long now = System.currentTimeMillis();
        if (asyncRefresherOrNull != null) {
            long effectiveTtlMs = Math.max(1000L, ttlMs);
            if (cached != null && (now - cached.cachedAtMs) <= effectiveTtlMs) {
                return cached.page;
            }
            if (refreshingBaltop.add(key)) {
                try {
                    asyncRefresherOrNull.execute(() -> {
                        try {
                            BaltopPage fresh = storage.getTopBalances(1, PLACEHOLDER_BALTOP_SIZE, excludeNonPlayer, excludeZero);
                            baltopCache.put(key, new CachedBaltop(fresh, System.currentTimeMillis()));
                        } catch (DatabaseException ignored) {
                        } finally {
                            refreshingBaltop.remove(key);
                        }
                    });
                } catch (RuntimeException rejected) {
                    refreshingBaltop.remove(key);
                }
            }
            return cached != null ? cached.page : new BaltopPage(List.of(), 1, 1, 0, 0L);
        }
        if (ttlMs > 0L && cached != null && (now - cached.cachedAtMs) <= ttlMs) {
            return cached.page;
        }
        BaltopPage fresh = storage.getTopBalances(1, PLACEHOLDER_BALTOP_SIZE, excludeNonPlayer, excludeZero);
        if (ttlMs > 0L) {
            if (baltopCache.size() > 256) {
                baltopCache.clear();
            }
            baltopCache.put(key, new CachedBaltop(fresh, System.currentTimeMillis()));
        }
        return fresh;
    }

    public int getPlayerRank(UUID uuid, EconomyConfig cfg) {
        return getPlayerRank(uuid, cfg, null);
    }

    public int getPlayerRank(UUID uuid, EconomyConfig cfg, Executor asyncRefresherOrNull) {
        if (uuid == null) {
            return -1;
        }
        boolean excludeNonPlayer = cfg.baltop().excludeNonPlayerAccounts();
        boolean excludeZero = cfg.baltop().excludeZeroBalances();
        long ttlMs = cfg.baltop().cacheSeconds() * 1000L;

        RankCacheKey key = new RankCacheKey(uuid, excludeNonPlayer, excludeZero);
        CachedRank cached = rankCache.get(key);
        long now = System.currentTimeMillis();
        if (asyncRefresherOrNull != null) {
            long effectiveTtlMs = Math.max(1000L, ttlMs);
            if (cached != null && (now - cached.cachedAtMs) <= effectiveTtlMs) {
                return cached.rank;
            }
            if (refreshingRanks.add(key)) {
                try {
                    asyncRefresherOrNull.execute(() -> {
                        try {
                            int fresh = storage.getPlayerRank(uuid, excludeNonPlayer, excludeZero);
                            if (rankCache.size() > MAX_BALANCE_CACHE_ENTRIES) {
                                rankCache.clear();
                            }
                            rankCache.put(key, new CachedRank(fresh, System.currentTimeMillis()));
                        } catch (DatabaseException ignored) {
                        } finally {
                            refreshingRanks.remove(key);
                        }
                    });
                } catch (RuntimeException rejected) {
                    refreshingRanks.remove(key);
                }
            }
            return cached != null ? cached.rank : -1;
        }
        if (ttlMs > 0L && cached != null && (now - cached.cachedAtMs) <= ttlMs) {
            return cached.rank;
        }
        int fresh = storage.getPlayerRank(uuid, excludeNonPlayer, excludeZero);
        if (ttlMs > 0L) {
            if (rankCache.size() > MAX_BALANCE_CACHE_ENTRIES) {
                rankCache.clear();
            }
            rankCache.put(key, new CachedRank(fresh, System.currentTimeMillis()));
        }
        return fresh;
    }

    public List<PendingNotification> claimPendingNotifications(UUID recipientUuid) {
        if (!tryEnterLocalMutation()) {
            return List.of();
        }
        try {
            return storage.claimPendingNotifications(recipientUuid);
        } finally {
            exitLocalMutation();
        }
    }

    public void requeuePendingNotifications(List<PendingNotification> notifications) {
        if (notifications == null || notifications.isEmpty() || !tryEnterLocalMutation()) {
            return;
        }
        try {
            storage.requeuePendingNotifications(notifications);
        } finally {
            exitLocalMutation();
        }
    }

    public AuditPage getAuditLogs(UUID targetFilterOrNull, int page, int pageSize) {
        return storage.getAuditLogs(targetFilterOrNull, page, pageSize);
    }

    /**
     * Prunes expired audit logs in bounded batches (at most 10 batches of 1,000 rows per invocation).
     *
     * @return total rows deleted
     */
    public int pruneExpiredAuditLogs() {
        EconomyConfig cfg = config();
        if (!cfg.auditLog().enabled() || cfg.auditLog().retentionDays() <= 0) {
            return 0;
        }
        if (!tryEnterLocalMutation()) {
            return 0;
        }
        try {
            long cutoff = System.currentTimeMillis() - (cfg.auditLog().retentionDays() * 86_400_000L);
            int totalDeleted = 0;
            for (int batch = 0; batch < 10; batch++) {
                if (maintenanceMode.get()) {
                    break;
                }
                int deleted = storage.pruneAuditLogs(cutoff, 1000);
                totalDeleted += deleted;
                if (deleted < 1000) {
                    break;
                }
            }
            return totalDeleted;
        } finally {
            exitLocalMutation();
        }
    }

    // ---- Package-private test inspection helper ----

    int balanceCacheSize() {
        return balanceCache.size();
    }

    // ---- Race-free per-UUID balance cache helpers ----

    private long captureReadGeneration(UUID uuid) {
        BalanceSlot slot = balanceCache.get(uuid);
        if (slot == null) {
            return 0L;
        }
        // Any write currently in flight makes this read's snapshot potentially stale -> do not cache
        return slot.inFlightWrites > 0 ? -1L : slot.generation;
    }

    private long beginWrite(UUID uuid) {
        if (uuid == null) {
            return 0L;
        }
        BalanceSlot slot = balanceCache.compute(uuid, (k, prev) -> {
            long nextGen = (prev == null ? 0L : prev.generation) + 1L;
            int nextInFlight = (prev == null ? 0 : prev.inFlightWrites) + 1;
            return new BalanceSlot(nextGen, nextInFlight, false, 0L, 0L);
        });
        return slot.generation;
    }

    private void endWrite(UUID uuid, boolean succeeded, long balanceAfterCents, long writeGen) {
        if (uuid == null) {
            return;
        }
        boolean cacheEnabled = config().balanceCacheTtlMs() > 0L;
        if (cacheEnabled) {
            evictBalanceCacheIfFull();
        }
        long now = System.currentTimeMillis();
        balanceCache.compute(uuid, (k, prev) -> {
            if (prev == null) {
                return null;
            }
            int remaining = Math.max(0, prev.inFlightWrites - 1);
            // Always advance generation on completion so concurrent reads cannot publish stale snapshots
            long nextGen = prev.generation + 1L;
            if (!cacheEnabled) {
                // Never retain tombstones when caching is disabled
                return remaining == 0 ? null : new BalanceSlot(nextGen, remaining, false, 0L, 0L);
            }
            // Publish ONLY when no other write overlapped (prev.generation == writeGen && remaining == 0)
            if (succeeded && remaining == 0 && prev.generation == writeGen) {
                return new BalanceSlot(nextGen, 0, true, balanceAfterCents, now);
            }
            return new BalanceSlot(nextGen, remaining, false, 0L, 0L);
        });
    }

    private void finishReadCache(UUID uuid, long balanceCents, long expectedGen, boolean forceStore) {
        if (uuid == null || expectedGen < 0L) {
            return;
        }
        if (!forceStore && config().balanceCacheTtlMs() <= 0L) {
            return;
        }
        evictBalanceCacheIfFull();
        long now = System.currentTimeMillis();
        balanceCache.compute(uuid, (k, prev) -> {
            long curGen = prev == null ? 0L : prev.generation;
            int inFlight = prev == null ? 0 : prev.inFlightWrites;
            if (inFlight == 0 && curGen == expectedGen) {
                return new BalanceSlot(curGen, 0, true, balanceCents, now);
            }
            return prev;
        });
    }

    private void evictBalanceCacheIfFull() {
        if (balanceCache.size() > MAX_BALANCE_CACHE_ENTRIES) {
            balanceCache.clear();
        }
    }

    private AuditSpec filterAudit(AuditSpec audit, boolean isVaultSource) {
        if (audit == null) {
            return null;
        }
        EconomyConfig cfg = config();
        if (!cfg.auditLog().enabled()) {
            return null;
        }
        if (isVaultSource && !cfg.auditLog().logVaultTransactions()) {
            return null;
        }
        return audit;
    }
}
