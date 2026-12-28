package id.ikuradachi.onmitsu.extension.crunchyroll;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Pure Java match-and-sync loop with per-item failure isolation and exponential backoff.
 */
final class AniListSyncQueue {
    static final long MIN_RETRY_MS = TimeUnit.MINUTES.toMillis(1);
    static final long MAX_RETRY_MS = TimeUnit.HOURS.toMillis(1);

    interface MatchLookup {
        String findMatch(String id) throws Exception;
    }

    interface MediaSync {
        AniListClient.SyncResult syncMedia(int mediaId, int number) throws Exception;
    }

    private static final class PendingGroup {
        int maxNumber;
        final Map<String, String> done = new LinkedHashMap<>();
    }

    private final AniListStore store;
    private final MediaSync mediaSync;
    private final Runnable onDisconnect;
    private final Consumer<AniListClient.SyncResult> onSynced;
    private final LongSupplier clock;
    private final BiConsumer<String, Throwable> warn;

    private volatile long retryAt;
    private volatile long retryDelay = MIN_RETRY_MS;

    AniListSyncQueue(AniListStore store, MediaSync mediaSync, Runnable onDisconnect,
                     Consumer<AniListClient.SyncResult> onSynced, LongSupplier clock,
                     BiConsumer<String, Throwable> warn) {
        this.store = store;
        this.mediaSync = mediaSync;
        this.onDisconnect = onDisconnect;
        this.onSynced = onSynced;
        this.clock = clock;
        this.warn = warn;
    }

    void resetRetry() {
        retryAt = 0;
        retryDelay = MIN_RETRY_MS;
    }

    long retryAt() {
        return retryAt;
    }

    long retryDelay() {
        return retryDelay;
    }

    private void scheduleRetry(Exception e) {
        boolean limited = e instanceof AniListClient.RateLimitException;
        retryAt = clock.getAsLong()
                + (limited ? ((AniListClient.RateLimitException) e).waitMs : retryDelay);
        if (!limited) retryDelay = Math.min(retryDelay * 2, MAX_RETRY_MS);
    }

    void syncPending(MatchLookup lookup) {
        if (clock.getAsLong() < retryAt) return;
        Exception retryError = null;
        Map<Integer, PendingGroup> groups = new LinkedHashMap<>();
        for (String id : store.pending()) {
            try {
                String match = lookup.findMatch(id);
                if (match == null) {
                    store.remove(AniListStore.PENDING + id);
                    store.markUnmatched(id);
                    continue;
                }
                String[] parts = match.split(":");
                int mediaId = Integer.parseInt(parts[0]);
                int number = Integer.parseInt(parts[1]);
                PendingGroup group = groups.computeIfAbsent(mediaId, k -> new PendingGroup());
                group.maxNumber = Math.max(group.maxNumber, number);
                group.done.put(id, parts[2]);
            } catch (AniListClient.DisconnectedException e) {
                onDisconnect.run();
                return;
            } catch (AniListClient.PermanentSyncException e) {
                warn.accept("dropping unrecoverable sync for " + id, e);
                store.remove(AniListStore.PENDING + id);
                store.markUnmatched(id);
            } catch (AniListClient.RateLimitException e) {
                warn.accept("match failed for " + id + ", will retry", e);
                scheduleRetry(e);
                return;
            } catch (Exception e) {
                warn.accept("match failed for " + id + ", will retry", e);
                if (retryError == null) retryError = e;
            }
        }

        for (Map.Entry<Integer, PendingGroup> item : groups.entrySet()) {
            int mediaId = item.getKey();
            PendingGroup group = item.getValue();
            try {
                AniListClient.SyncResult synced = mediaSync.syncMedia(mediaId, group.maxNumber);
                onSynced.accept(synced);
                store.finishSynced(group.done);
            } catch (AniListClient.DisconnectedException e) {
                onDisconnect.run();
                return;
            } catch (AniListClient.PermanentSyncException e) {
                warn.accept("dropping unrecoverable sync for media " + mediaId, e);
                store.dropPending(group.done.keySet());
                store.markUnmatchedAll(group.done.keySet());
            } catch (AniListClient.RateLimitException e) {
                warn.accept("sync failed for media " + mediaId + ", will retry", e);
                scheduleRetry(e);
                return;
            } catch (Exception e) {
                warn.accept("sync failed for media " + mediaId + ", will retry", e);
                if (retryError == null) retryError = e;
            }
        }

        // Preserve backoff when healthy groups synced alongside a failing item.
        if (retryError != null) {
            scheduleRetry(retryError);
        } else {
            resetRetry();
        }
    }
}
