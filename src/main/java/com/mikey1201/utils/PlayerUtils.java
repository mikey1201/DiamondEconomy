package com.mikey1201.utils;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider.AccountRecord;

/**
 * Non-blocking, Folia-safe player/account resolution utilities.
 *
 * Splits Bukkit/Folia server-thread capture ({@link #captureOnServerThread}) from
 * asynchronous database resolution ({@link #resolveAsync}) so async DB workers
 * never touch Bukkit player registries or visibility checks, and never trigger
 * blocking Mojang API HTTP requests.
 */
public final class PlayerUtils {

    private static final Method GET_OFFLINE_PLAYER_IF_CACHED = findPaperCachedOfflineMethod();

    private PlayerUtils() {
    }

    public record ResolvedAccount(
            UUID uuid,
            String displayName,
            boolean isPlayer,
            Player onlinePlayer
    ) {
    }

    /**
     * Immutable snapshot of Bukkit-thread player visibility & Paper cached-offline
     * lookup, safe to pass across threads into async DB tasks.
     */
    public record CapturedTarget(
            UUID onlineUuid,
            String onlineName,
            Player onlinePlayer,
            UUID cachedOfflineUuid,
            String cachedOfflineName
    ) {
    }

    private static Method findPaperCachedOfflineMethod() {
        try {
            return Bukkit.class.getMethod("getOfflinePlayerIfCached", String.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * Captures exact/case-insensitive online match (respecting vanish visibility
     * when {@code viewerOrNull} is non-null) and Paper's non-blocking cached
     * offline player on the calling server/region thread.
     */
    public static CapturedTarget captureOnServerThread(String inputName, Player viewerOrNull) {
        if (inputName == null || inputName.isBlank()) {
            return new CapturedTarget(null, null, null, null, null);
        }

        Player online = Bukkit.getPlayerExact(inputName);
        if (online != null && (!online.isOnline() || (viewerOrNull != null && !viewerOrNull.canSee(online)))) {
            online = null;
        }
        if (online == null) {
            // Case-insensitive exact match among currently online players (never prefix matching)
            for (Player candidate : Bukkit.getOnlinePlayers()) {
                if (candidate.isOnline()
                        && candidate.getName().equalsIgnoreCase(inputName)
                        && (viewerOrNull == null || viewerOrNull.canSee(candidate))) {
                    online = candidate;
                    break;
                }
            }
        }
        if (online != null) {
            return new CapturedTarget(online.getUniqueId(), online.getName(), online, null, null);
        }

        OfflinePlayer cached = getCachedOfflinePlayer(inputName);
        if (cached != null) {
            String name = cached.getName() != null ? cached.getName() : inputName;
            return new CapturedTarget(null, null, null, cached.getUniqueId(), name);
        }
        return new CapturedTarget(null, null, null, null, null);
    }

    /**
     * Completes account resolution on an async DB thread using a previously
     * captured server-thread snapshot. Performs zero Bukkit API calls.
     */
    public static ResolvedAccount resolveAsync(String exactName, CapturedTarget captured, EconomyService service) {
        if (exactName == null || exactName.isBlank()) {
            return null;
        }
        if (captured != null && captured.onlineUuid() != null) {
            return new ResolvedAccount(captured.onlineUuid(), captured.onlineName(), true, captured.onlinePlayer());
        }
        if (service != null) {
            Optional<AccountRecord> record = service.findAccountByName(exactName);
            if (record.isPresent()) {
                AccountRecord rec = record.get();
                String name = (rec.name() != null && !rec.name().isEmpty()) ? rec.name() : exactName;
                return new ResolvedAccount(rec.uuid(), name, rec.isPlayer(), null);
            }
        }
        if (captured != null && captured.cachedOfflineUuid() != null) {
            return new ResolvedAccount(captured.cachedOfflineUuid(), captured.cachedOfflineName(), true, null);
        }
        return null;
    }

    /**
     * Convenience synchronous wrapper combining server-thread capture and DB lookup.
     */
    public static ResolvedAccount resolveAccount(String exactName, EconomyService service) {
        CapturedTarget captured = captureOnServerThread(exactName, null);
        return resolveAsync(exactName, captured, service);
    }

    /**
     * Non-blocking Paper cached offline player lookup (never triggers Mojang HTTP).
     * Returns null on Spigot or if the player has never played on the server.
     */
    public static OfflinePlayer getCachedOfflinePlayer(String exactName) {
        if (exactName == null || exactName.isBlank() || GET_OFFLINE_PLAYER_IF_CACHED == null) {
            return null;
        }
        try {
            Object result = GET_OFFLINE_PLAYER_IF_CACHED.invoke(null, exactName);
            if (result instanceof OfflinePlayer cached && (cached.hasPlayedBefore() || cached.isOnline())) {
                return cached;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return null;
    }
}
