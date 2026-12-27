package id.ikuradachi.onmitsu.extension.crunchyroll;

import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Updates AniList progress when an episode is mostly watched. All work runs on one background
 * thread and does nothing until the user connects an account.
 */
@SuppressWarnings("unused")
public final class AniListSyncHelper {
    private static final String TAG = "OnmitsuAniList";
    private static final long TIMEOUT_SECONDS = 60;

    private static final String CLIENT_ID = "61622";
    private static final String LOGIN_URL =
            "https://anilist.co/api/v2/oauth/authorize?client_id=" + CLIENT_ID + "&response_type=token";
    private static final String API_URL = "https://graphql.anilist.co";
    private static final String EPISODES_URL = "https://api.ani.zip/mappings?anilist_id=";
    private static final String ENTRY_FIELDS = "id episodes format title{userPreferred} "
            + "startDate{year month day}";
    private static final String SCHEDULE_FIELDS = " airingSchedule(perPage:50){nodes{episode airingAt}}";

    private static final double WATCHED = 0.8;
    private static final int API_TIMEOUT_MS = 20_000;
    private static final int ANIZIP_TIMEOUT_MS = 5_000;
    private static final int ANIZIP_MAX_FAILURES = 2;
    private static final long ANIZIP_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long UNMATCHED_SEASON_TTL_MS = TimeUnit.HOURS.toMillis(24);
    private static final long LOGIN_WINDOW_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long MIN_RETRY_MS = TimeUnit.MINUTES.toMillis(1);
    private static final long MAX_RETRY_MS = TimeUnit.HOURS.toMillis(1);

    private static final String TOKEN = "token";
    private static final String USER = "user";
    private static final String LOGIN_STARTED = "login_started";
    /** Watched but not yet confirmed by AniList. */
    private static final String PENDING = "pending.";
    private static final String DONE = "done.";
    /** Episode to "mediaId:episode:season". */
    private static final String MATCH = "match.";
    /** Season to its original-language season; the keys below use the latter. */
    private static final String ORIGINAL = "original.";
    /** "mediaId,mediaId:matched:episodes". */
    private static final String SUMMARY = "summary.";
    /** The user's own choice: media IDs separated by commas, or OFF. */
    private static final String CHOICE = "choice.";
    private static final String TITLE = "title.";
    static final String OFF = "off";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Executor WORKER = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new PriorityBlockingQueue<>(), task -> {
        Thread thread = new Thread(task, TAG);
        thread.setDaemon(true);
        return thread;
    });
    private static final Executor DISK = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, TAG + "Disk");
        thread.setDaemon(true);
        return thread;
    });

    private static final Set<String> UNMATCHED = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> UNMATCHED_SEASONS = new ConcurrentHashMap<>();
    private static volatile Object contentService;

    private static Properties state;
    private static volatile boolean stateLoaded;
    private static volatile String connectedUser;
    private static long stateVersion;
    private static long savedVersion;

    // Used only on the worker thread.
    private static final Map<String, Object> PANELS = new HashMap<>();
    private static final Map<String, JSONArray> SEARCHES = new HashMap<>();
    private static final Map<Integer, String> TITLES = new HashMap<>();
    private static long limitedUntil;
    private static int aniZipFailures;
    private static long aniZipDisabledUntil;
    private static volatile long retryAt;
    private static volatile long retryDelay = MIN_RETRY_MS;

    private AniListSyncHelper() {}

    /** Work for the background thread. Syncing goes before anything the user asked to see. */
    private static final class Job implements Runnable, Comparable<Job> {
        private static final AtomicLong COUNT = new AtomicLong();

        private final boolean sync;
        private final long order = COUNT.incrementAndGet();
        private final Runnable work;

        Job(boolean sync, Runnable work) {
            this.sync = sync;
            this.work = work;
        }

        @Override
        public void run() {
            work.run();
        }

        @Override
        public int compareTo(Job other) {
            return sync != other.sync ? (sync ? -1 : 1) : Long.compare(order, other.order);
        }
    }

    /** An AniList title the user can choose. */
    static final class Option {
        final int id;
        final String text;

        Option(int id, String text) {
            this.id = id;
            this.text = text;
        }
    }

    /** Receives a result on the main thread, or the reason there is none. */
    interface Callback<T> {
        void done(T result, String error);
    }

    /** AniList no longer accepts the token. */
    private static final class DisconnectedException extends IOException {
        DisconnectedException() {
            super("AniList token rejected");
        }
    }

    /** AniList asked to wait. */
    private static final class RateLimitException extends IOException {
        final long waitMs;

        RateLimitException(long waitMs) {
            super("AniList rate limit, waiting " + waitMs + " ms");
            this.waitMs = waitMs;
        }
    }

    /** Episode or AniList entry no longer exists; retrying cannot succeed. */
    private static final class PermanentSyncException extends IOException {
        PermanentSyncException(String message) {
            super(message);
        }
    }

    // Hooks. They must return immediately and never throw.

    /** Called on every playhead save: on play, on pause and every 10 seconds. */
    public static void onSavePlayhead(Object service, Object body) {
        contentService = service;
        WORKER.execute(new Job(true, () -> {
            try {
                if (get(TOKEN) == null) return;
                onPositions(service, Collections.singletonMap(
                        (String) get(body, "getContentId"), (Long) get(body, "getPlayhead")));
            } catch (Throwable t) {
                Log.w(TAG, "playhead failed", t);
            }
        }));
    }

    /** Called when positions from offline viewing are uploaded. */
    public static void onSavePlayheadBatch(Object service, Object body) {
        contentService = service;
        WORKER.execute(new Job(true, () -> {
            try {
                if (get(TOKEN) == null) return;
                Map<String, Long> positions = new HashMap<>();
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) get(body, "getBatch")).entrySet()) {
                    positions.put((String) entry.getKey(), (Long) get(entry.getValue(), "getPlayhead"));
                }
                onPositions(service, positions);
            } catch (Throwable t) {
                Log.w(TAG, "playhead batch failed", t);
            }
        }));
    }

    /** Called when an anime page loads a season; keeps the service for checks before playback. */
    public static void onGetEpisodes(Object service) {
        contentService = service;
    }

    private static final class PendingGroup {
        int maxNumber;
        final Map<String, String> done = new LinkedHashMap<>();
    }

    private static void scheduleRetry(Exception e) {
        boolean limited = e instanceof RateLimitException;
        retryAt = System.currentTimeMillis()
                + (limited ? ((RateLimitException) e).waitMs : retryDelay);
        if (!limited) retryDelay = Math.min(retryDelay * 2, MAX_RETRY_MS);
    }

    private static void onPositions(Object service, Map<String, Long> seconds) {
        Map<String, String> newlyPending = new HashMap<>();
        for (Map.Entry<String, Long> position : seconds.entrySet()) {
            String id = position.getKey();
            if (id == null || UNMATCHED.contains(id)
                    || get(DONE + id) != null || get(PENDING + id) != null) {
                continue;
            }
            try {
                long duration = (Long) get(metadata(service, id), "getDurationMs");
                if (duration > 0 && position.getValue() * 1000 >= duration * WATCHED) {
                    newlyPending.put(PENDING + id, "");
                }
            } catch (Exception e) {
                Log.w(TAG, "no duration for " + id, e);
            }
        }
        if (!newlyPending.isEmpty()) record(newlyPending);

        if (System.currentTimeMillis() < retryAt) return;
        Map<Integer, PendingGroup> groups = new LinkedHashMap<>();
        for (String id : pending()) {
            try {
                String match = findMatch(service, id);
                if (match == null) {
                    Log.i(TAG, "no AniList match for " + id);
                    remove(PENDING + id);
                    UNMATCHED.add(id);
                    continue;
                }
                String[] parts = match.split(":");
                int mediaId = Integer.parseInt(parts[0]);
                int number = Integer.parseInt(parts[1]);
                PendingGroup group = groups.computeIfAbsent(mediaId, k -> new PendingGroup());
                group.maxNumber = Math.max(group.maxNumber, number);
                group.done.put(id, parts[2]);
            } catch (DisconnectedException e) {
                disconnect();
                toast("AniList disconnected, connect again");
                return;
            } catch (PermanentSyncException e) {
                Log.w(TAG, "dropping unrecoverable sync for " + id, e);
                remove(PENDING + id);
                UNMATCHED.add(id);
            } catch (Exception e) {
                Log.w(TAG, "match failed for " + id + ", will retry", e);
                scheduleRetry(e);
                return;
            }
        }

        for (Map.Entry<Integer, PendingGroup> item : groups.entrySet()) {
            int mediaId = item.getKey();
            PendingGroup group = item.getValue();
            try {
                syncMedia(mediaId, group.maxNumber, group.done.size());
                finishSynced(group.done);
                retryAt = 0;
                retryDelay = MIN_RETRY_MS;
            } catch (DisconnectedException e) {
                disconnect();
                toast("AniList disconnected, connect again");
                return;
            } catch (PermanentSyncException e) {
                Log.w(TAG, "dropping unrecoverable sync for media " + mediaId, e);
                dropPending(group.done.keySet());
                UNMATCHED.addAll(group.done.keySet());
            } catch (Exception e) {
                Log.w(TAG, "sync failed for media " + mediaId + ", will retry", e);
                scheduleRetry(e);
                return;
            }
        }
    }

    private static void syncMedia(int mediaId, int number, int episodes) throws Exception {
        JSONObject media = graphql("query($id:Int){Media(id:$id){episodes title{userPreferred} "
                + "mediaListEntry{status progress}}}", new JSONObject().put("id", mediaId), true)
                .optJSONObject("Media");
        if (media == null) throw new PermanentSyncException("AniList media not found: " + mediaId);
        Integer total = media.isNull("episodes") ? null : (Integer) media.getInt("episodes");
        JSONObject entry = media.optJSONObject("mediaListEntry");
        int progress = AniListMatcher.progressToSend(number, total,
                entry == null ? null : entry.optString("status"),
                entry == null ? 0 : entry.optInt("progress"));
        if (progress > 0) {
            String status = total != null && progress == total ? "COMPLETED" : "CURRENT";
            int saved = graphql("mutation($id:Int,$progress:Int,$status:MediaListStatus){"
                            + "SaveMediaListEntry(mediaId:$id,progress:$progress,status:$status){progress}}",
                    new JSONObject().put("id", mediaId).put("progress", progress).put("status", status), true)
                    .getJSONObject("SaveMediaListEntry").getInt("progress");
            if (saved != progress) throw new IOException("AniList saved " + saved + ", not " + progress);
            toast("AniList: " + media.getJSONObject("title").optString("userPreferred")
                    + " \u2192 episode " + progress);
        }
        Log.i(TAG, "synced " + episodes + " ep(s) as " + mediaId + ":" + number
                + (progress > 0 ? "" : ", already up to date"));
    }

    // Matching.

    /** Returns "mediaId:episode:season", or null if the episode has no clear match. */
    private static String findMatch(Object service, String id) throws Exception {
        Object meta = metadata(service, id);
        String season = (String) get(meta, "getSeasonId");
        if (season == null || season.isEmpty()) return null;
        Object original = original(meta);
        String origSeason = null;
        if (original != null) {
            String origId = (String) get(original, "getAssetId");
            String candidateSeason = (String) get(original, "getSeasonId");
            if (origId != null && !origId.isEmpty() && candidateSeason != null && !candidateSeason.isEmpty()) {
                id = origId;
                origSeason = candidateSeason;
            }
        }
        String canonicalSeason = origSeason != null ? origSeason : season;
        Map<String, String> originals = new HashMap<>();
        originals.put(ORIGINAL + season, canonicalSeason);
        originals.put(ORIGINAL + canonicalSeason, canonicalSeason);
        record(originals);
        season = canonicalSeason;
        if (OFF.equals(get(CHOICE + season))) return null;
        if (get(MATCH + id) == null && !isUnmatchedSeason(season)) {
            matchSeason(loadSeason(service, season));
        }
        return get(MATCH + id);
    }

    /** The original-language version of an episode. Dubs can have other names and dates. */
    private static Object original(Object meta) throws Exception {
        List<?> versions = (List<?>) get(meta, "getVersions");
        if (versions != null) {
            for (Object version : versions) {
                if (Boolean.TRUE.equals(get(version, "getOriginal"))) return version;
            }
        }
        return null;
    }

    /** A Crunchyroll season, in the order of the app. */
    private static final class Season {
        String id;
        String series;
        String title;
        String original;
        final List<String> ids = new ArrayList<>();
        final List<AniListMatcher.Episode> episodes = new ArrayList<>();
    }

    private static Season loadSeason(Object service, String seasonId) throws Exception {
        Season season = new Season();
        season.id = seasonId;
        season.original = seasonId;
        List<String> ids = new ArrayList<>();
        for (Object episode : data(call(service, "getEpisodes", seasonId))) {
            ids.add((String) get(episode, "getId"));
        }
        // Only panels have the air date.
        Map<String, Object> panels = new HashMap<>();
        if (!ids.isEmpty()) {
            for (Object panel : data(call(service, "getPanels", String.join(",", ids), null))) {
                panels.put((String) get(panel, "getId"), panel);
            }
        }
        for (String id : ids) {
            Object panel = panels.get(id);
            if (panel == null) continue;
            Object meta = get(panel, "getEpisodeMetadata");
            if (season.ids.isEmpty()) {
                season.series = (String) get(meta, "getParentTitle");
                season.title = (String) get(meta, "getSeasonTitle");
            }
            Object original = original(meta);
            if (original != null && season.original.equals(seasonId)) {
                String origSeason = (String) get(original, "getSeasonId");
                if (origSeason != null && !origSeason.isEmpty()) season.original = origSeason;
            }
            season.ids.add(id);
            season.episodes.add(new AniListMatcher.Episode((String) get(panel, "getTitle"),
                    date((String) get(meta, "getEpisodeAirDate"))));
        }
        if (season.ids.isEmpty()) throw new IOException("no episodes in season " + seasonId);
        return season;
    }

    private static void matchSeason(Season season) throws Exception {
        String choice = get(CHOICE + season.id);
        Map<Integer, AniListMatcher.Ref> matches;
        if (choice == null) {
            matches = matchEpisodes(season.episodes, season.series, season.title);
        } else {
            Map<Integer, AniListMatcher.Entry> found = new HashMap<>();
            JSONArray ids = new JSONArray("[" + choice + "]");
            search(found, "$ids:[Int]", "id_in:$ids", new JSONObject().put("ids", ids));
            if (found.size() != ids.length()) throw new PermanentSyncException("AniList entry missing: " + choice);
            matches = AniListMatcher.matchChosen(season.episodes, found.values());
        }
        Map<String, String> saved = new HashMap<>();
        Set<String> media = new LinkedHashSet<>();
        int matched = 0;
        for (int i = 0; i < season.ids.size(); i++) {
            String key = MATCH + season.ids.get(i);
            AniListMatcher.Ref ref = matches.get(i);
            // The user may have seen the saved match, so a new episode must not change it.
            String match = get(key);
            if (match == null && ref != null) {
                match = ref.id + ":" + ref.number + ":" + season.id;
                String title = TITLES.get(ref.id);
                if (title != null) saved.put(TITLE + ref.id, title);
            }
            if (match == null) continue;
            matched++;
            media.add(match.split(":")[0]);
            saved.put(key, match);
        }
        Log.i(TAG, "season " + season.id + ": matched " + matched + " of " + season.ids.size());
        if (!media.isEmpty()) {
            saved.put(SUMMARY + season.id, String.join(",", media) + ":" + matched + ":" + season.ids.size());
        }
        replaceSeasonMatches(season.id, saved);
    }

    private static Map<Integer, AniListMatcher.Ref> matchEpisodes(
            List<AniListMatcher.Episode> episodes, String series, String season) throws Exception {
        Map<Integer, AniListMatcher.Entry> found = new LinkedHashMap<>();
        Map<Integer, AniListMatcher.Ref> best = Collections.emptyMap();
        for (String query : AniListMatcher.queries(series, season == null ? "" : season)) {
            SEARCHES.put(query, search(found, "$q:String", "search:$q", new JSONObject().put("q", query)));
            Map<Integer, AniListMatcher.Ref> matches = AniListMatcher.match(episodes, found.values());
            if (matches.size() > best.size()) best = matches;
            if (best.size() == episodes.size()) return best;
        }

        // Long franchises have more entries than one search returns: look near the missing date.
        LocalDate missing = null;
        int dated = 0;
        for (int i = 0; i < episodes.size(); i++) {
            if (best.containsKey(i) || episodes.get(i).date == null) continue;
            if (dated++ == 0) missing = episodes.get(i).date;
        }
        if ((dated > 1 || best.isEmpty() && dated == 1) && series != null && !series.isEmpty()) {
            search(found, "$q:String,$from:FuzzyDateInt,$to:FuzzyDateInt",
                    "search:$q,startDate_greater:$from,startDate_lesser:$to",
                    new JSONObject().put("q", series)
                            .put("from", fuzzy(missing.minusDays(4))).put("to", fuzzy(missing.plusDays(4))));
            Map<Integer, AniListMatcher.Ref> matches = AniListMatcher.match(episodes, found.values());
            if (matches.size() > best.size()) best = matches;
        }
        return best;
    }

    private static JSONArray query(String variables, String filter, String fields, JSONObject values)
            throws Exception {
        int perPage = values.has("ids") ? 50 : 10;
        return graphql("query(" + variables + "){Page(perPage:" + perPage + "){media(type:ANIME," + filter + "){"
                + fields + "}}}", values, false).getJSONObject("Page").getJSONArray("media");
    }

    /** Adds the found entries that are new, with their episode dates and names. */
    private static JSONArray search(Map<Integer, AniListMatcher.Entry> found, String variables,
                                    String filter, JSONObject values) throws Exception {
        JSONArray results = query(variables, filter, ENTRY_FIELDS + SCHEDULE_FIELDS, values);
        for (int i = 0; i < results.length(); i++) {
            JSONObject media = results.getJSONObject(i);
            int id = media.getInt("id");
            TITLES.put(id, media.getJSONObject("title").optString("userPreferred"));
            if (found.containsKey(id)) continue;
            JSONObject start = media.getJSONObject("startDate");
            AniListMatcher.Entry entry = new AniListMatcher.Entry(id,
                    media.isNull("episodes") ? null : (Integer) media.getInt("episodes"),
                    start.isNull("year") || start.isNull("month") || start.isNull("day") ? null
                            : LocalDate.of(start.getInt("year"), start.getInt("month"), start.getInt("day")));

            if (System.currentTimeMillis() >= aniZipDisabledUntil) {
                try {
                    JSONObject episodes = new JSONObject(request(EPISODES_URL + id, null, null, ANIZIP_TIMEOUT_MS))
                            .optJSONObject("episodes");
                    aniZipFailures = 0;
                    if (episodes != null) {
                        for (Iterator<String> keys = episodes.keys(); keys.hasNext(); ) {
                            String key = keys.next();
                            if (!key.matches("\\d{1,5}")) continue; // specials: S1, S2...
                            JSONObject episode = episodes.getJSONObject(key);
                            JSONObject title = episode.optJSONObject("title");
                            entry.add(Integer.parseInt(key), date(episode.optString("airdate")),
                                    title == null || title.isNull("en") ? "" : title.getString("en"));
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "ani.zip failed for " + id, e);
                    if (++aniZipFailures >= ANIZIP_MAX_FAILURES) {
                        aniZipDisabledUntil = System.currentTimeMillis() + ANIZIP_COOLDOWN_MS;
                        aniZipFailures = 0;
                        Log.w(TAG, "ani.zip paused for 5 minutes after consecutive failures");
                    }
                }
            }
            JSONObject schedule = media.optJSONObject("airingSchedule");
            JSONArray airings = schedule == null ? null : schedule.optJSONArray("nodes");
            if (airings != null) {
                for (int j = 0; j < airings.length(); j++) {
                    JSONObject airing = airings.getJSONObject(j);
                    entry.add(airing.getInt("episode"), Instant.ofEpochSecond(airing.getLong("airingAt"))
                            .atOffset(ZoneOffset.ofHours(9)).toLocalDate(), "");
                }
            }
            found.put(id, entry);
        }
        return results;
    }

    // The AniList line on the anime page. These methods are called on the main thread.

    private static String canonical(String seasonId) {
        if (seasonId == null) return null;
        String original = get(ORIGINAL + seasonId);
        return original != null ? original : seasonId;
    }

    private static boolean isUnmatchedSeason(String season) {
        Long until = UNMATCHED_SEASONS.get(season);
        if (until == null) return false;
        if (System.currentTimeMillis() < until) return true;
        UNMATCHED_SEASONS.remove(season, until);
        return false;
    }

    /** Whether a check, a sync or the user has already decided about this season. */
    static boolean isDecided(String seasonId) {
        String season = canonical(seasonId);
        return season != null && (get(SUMMARY + season) != null || OFF.equals(get(CHOICE + season))
                || isUnmatchedSeason(season));
    }

    /** What is saved about a season, without any request. */
    static String describe(String seasonId) {
        if (!isDecided(seasonId)) return "AniList: tap to check match";
        String season = canonical(seasonId);
        if (OFF.equals(get(CHOICE + season))) return "AniList: sync off for this season";
        String summary = get(SUMMARY + season);
        if (summary == null) return "AniList: no match, won't sync \u00b7 tap to change";
        String[] parts = summary.split(":");
        StringBuilder titles = new StringBuilder();
        for (String id : parts[0].split(",")) {
            String title = get(TITLE + id);
            titles.append(titles.length() == 0 ? "" : " + ").append(title == null ? "AniList " + id : title);
        }
        int skipped = Integer.parseInt(parts[2]) - Integer.parseInt(parts[1]);
        return "AniList: " + titles + " \u00b7 " + parts[1] + " of " + parts[2] + " episodes"
                + (skipped == 0 ? "" : ", " + skipped + " skipped");
    }

    static boolean isOff(String seasonId) {
        String season = canonical(seasonId);
        return season != null && OFF.equals(get(CHOICE + season));
    }

    /** The entries this season syncs to. */
    static Set<Integer> currentEntries(String seasonId) {
        Set<Integer> entries = new LinkedHashSet<>();
        String season = canonical(seasonId);
        if (season == null) return entries;
        String choice = get(CHOICE + season);
        String summary = get(SUMMARY + season);
        if (choice == null && summary != null) choice = summary.split(":")[0];
        if (choice == null || choice.equals(OFF)) return entries;
        for (String id : choice.split(",")) entries.add(Integer.parseInt(id));
        return entries;
    }

    static void check(String seasonId, Callback<Void> callback) {
        lookUp(callback, () -> {
            matchSeason(originalSeason(seasonId));
            return null;
        });
    }

    /** Titles to choose from: what AniList finds for this season, and the current ones. */
    static void options(String seasonId, Callback<List<Option>> callback) {
        lookUp(callback, () -> {
            Season season = originalSeason(seasonId);
            Map<Integer, Option> options = new LinkedHashMap<>();
            for (String query : AniListMatcher.queries(season.series, season.title == null ? "" : season.title)) {
                addOptions(options, query);
            }
            for (int id : currentEntries(seasonId)) {
                String title = get(TITLE + id);
                if (!options.containsKey(id)) options.put(id, new Option(id, title == null ? "AniList " + id : title));
            }
            return new ArrayList<>(options.values());
        });
    }

    static void searchTitles(String query, Callback<List<Option>> callback) {
        lookUp(callback, () -> {
            Map<Integer, Option> options = new LinkedHashMap<>();
            addOptions(options, query);
            return new ArrayList<>(options.values());
        });
    }

    /** Saves the user's choice: media IDs separated by commas, OFF, or null to decide automatically again. */
    static void choose(String seasonId, String choice, Callback<Void> callback) {
        lookUp(callback, () -> {
            String target = OFF.equals(choice) ? get(ORIGINAL + seasonId) : null;
            if (target == null && OFF.equals(choice) && isDecided(seasonId)) {
                target = canonical(seasonId);
            }
            if (target != null) {
                forgetMatches(target);
                UNMATCHED.clear();
                record(Collections.singletonMap(CHOICE + target, OFF));
                return null;
            }
            Season season = originalSeason(seasonId);
            // Forget first, so a failed lookup cannot leave the old match in use.
            forgetMatches(season.id);
            UNMATCHED.clear();
            if (choice == null) {
                SEARCHES.clear();
                remove(CHOICE + season.id);
            } else {
                record(Collections.singletonMap(CHOICE + season.id, choice));
            }
            if (!OFF.equals(choice)) matchSeason(season);
            return null;
        });
    }

    private static <T> void lookUp(Callback<T> callback, Callable<T> lookup) {
        WORKER.execute(new Job(false, () -> {
            T result = null;
            String error = null;
            try {
                result = lookup.call();
            } catch (RateLimitException e) {
                error = "AniList: busy, try again in " + (e.waitMs / 1000 + 1) + " s";
            } catch (Exception e) {
                Log.w(TAG, "lookup failed", e);
                error = "AniList: check failed, tap to retry";
            }
            T done = result;
            String reason = error;
            MAIN.post(() -> callback.done(done, reason));
        }));
    }

    private static Season originalSeason(String seasonId) throws Exception {
        Object service = contentService;
        if (service == null) throw new IOException("page not loaded yet");
        String original = get(ORIGINAL + seasonId);
        Season season = loadSeason(service, original == null ? seasonId : original);
        if (original == null) {
            Map<String, String> originals = new HashMap<>();
            originals.put(ORIGINAL + seasonId, season.original);
            originals.put(ORIGINAL + season.original, season.original);
            record(originals);
            if (!season.original.equals(seasonId)) season = loadSeason(service, season.original);
        }
        return season;
    }

    private static void addOptions(Map<Integer, Option> options, String query) throws Exception {
        JSONArray results = SEARCHES.get(query);
        if (results == null) {
            results = query("$q:String", "search:$q", ENTRY_FIELDS, new JSONObject().put("q", query));
            SEARCHES.put(query, results);
        }
        for (int i = 0; i < results.length(); i++) {
            JSONObject media = results.getJSONObject(i);
            int id = media.getInt("id");
            String details = media.isNull("format") ? "" : media.getString("format").replace('_', ' ');
            if (!media.isNull("episodes")) details += " \u00b7 " + media.getInt("episodes") + " ep";
            JSONObject start = media.getJSONObject("startDate");
            if (!start.isNull("year")) details += " \u00b7 " + start.getInt("year");
            options.put(id, new Option(id, media.getJSONObject("title").optString("userPreferred")
                    + "\n" + details));
        }
    }

    private static LocalDate date(String text) {
        if (text == null || text.length() < 10) return null;
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static int fuzzy(LocalDate date) {
        return Integer.parseInt(date.format(DateTimeFormatter.BASIC_ISO_DATE));
    }

    // Login.

    static String user() {
        if (!stateLoaded) state();
        return connectedUser;
    }

    static void startLogin(Context context) {
        put(LOGIN_STARTED, Long.toString(System.currentTimeMillis()));
        try {
            context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(LOGIN_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException e) {
            remove(LOGIN_STARTED);
            toast("No browser found to open AniList");
        }
    }

    /** Accepts a token only shortly after the user tapped Connect, and only once. */
    static void finishLogin(Uri redirect) {
        String started = get(LOGIN_STARTED);
        remove(LOGIN_STARTED);
        String fragment = redirect == null ? null : redirect.getEncodedFragment();
        String token = fragment == null ? null
                : Uri.parse("?" + fragment).getQueryParameter("access_token");
        long age = started == null ? -1 : System.currentTimeMillis() - Long.parseLong(started);
        if (token == null || token.isEmpty() || age < 0 || age > LOGIN_WINDOW_MS) {
            toast("AniList was not connected");
            return;
        }
        WORKER.execute(new Job(true, () -> {
            try {
                String user = new JSONObject(request(API_URL,
                        new JSONObject().put("query", "{Viewer{name}}").toString(), token))
                        .getJSONObject("data").getJSONObject("Viewer").getString("name");
                connect(token, user);
                toast("AniList connected as " + user);
            } catch (Exception e) {
                Log.w(TAG, "login failed", e);
                toast("AniList was not connected");
            }
            MAIN.post(AniListLoginActivity::refreshRow);
        }));
    }

    // Requests.

    private static JSONObject graphql(String query, JSONObject variables, boolean asUser) throws Exception {
        String token = asUser ? get(TOKEN) : null;
        if (asUser && token == null) throw new DisconnectedException();
        long wait = limitedUntil - System.currentTimeMillis();
        if (wait > 0) throw new RateLimitException(wait);
        String body = new JSONObject().put("query", query).put("variables", variables).toString();
        JSONObject response = new JSONObject(request(API_URL, body, token));
        JSONArray errors = response.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            JSONObject first = errors.getJSONObject(0);
            String msg = first.optString("message", "GraphQL error");
            if (asUser && msg.contains("Invalid token")) throw new DisconnectedException();
            if (first.optInt("status") == 404 || "Not Found.".equals(msg)) {
                throw new PermanentSyncException("AniList not found: " + msg);
            }
            throw new IOException("AniList error: " + msg);
        }
        JSONObject data = response.optJSONObject("data");
        if (data == null) throw new IOException("AniList error: missing data");
        return data;
    }

    /** GET, or POST when there is a body. A missing page is an empty object. */
    private static String request(String url, String body, String token) throws IOException {
        return request(url, body, token, API_TIMEOUT_MS);
    }

    private static String request(String url, String body, String token, int timeoutMs) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            // The default value contains the device model.
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            connection.setRequestProperty("Accept", "application/json");
            if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = connection.getResponseCode();
            if (code == 404 && body == null) return "{}";
            if (code == 429) {
                long seconds = connection.getHeaderFieldInt("Retry-After", 60);
                long waitMs = TimeUnit.SECONDS.toMillis(Math.max(seconds, 1));
                if (url.equals(API_URL)) limitedUntil = System.currentTimeMillis() + waitMs;
                throw new RateLimitException(waitMs);
            }
            String text = read(code < 400 ? connection.getInputStream() : connection.getErrorStream());
            // AniList reports a bad token as 400 "Invalid token" and a missing one as 401.
            if (token != null && (code == 401 || code == 400 && text.contains("Invalid token"))) {
                throw new DisconnectedException();
            }
            if (code == 404 && url.equals(API_URL) && text.trim().startsWith("{")) return text;
            if (code >= 400) throw new IOException("HTTP " + code + " from " + connection.getURL().getHost());
            return text;
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream in) {
        if (in == null) return "";
        try (Scanner scanner = new Scanner(in, "UTF-8").useDelimiter("\\A")) {
            return scanner.hasNext() ? scanner.next() : "";
        }
    }

    // Saved state. Kept out of shared preferences, which Crunchyroll includes in cloud backups.

    private static Application app() throws Exception {
        return (Application) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
    }

    private static File file() throws Exception {
        return new File(app().getNoBackupFilesDir(), "onmitsu_anilist.properties");
    }

    private static void syncUserCache() {
        connectedUser = state == null || state.getProperty(TOKEN) == null
                ? null : state.getProperty(USER);
    }

    private static synchronized Properties state() {
        if (state == null) {
            Properties loaded = new Properties();
            try {
                File file = file();
                if (file.exists()) {
                    try (InputStream in = new FileInputStream(file)) {
                        loaded.load(in);
                    }
                }
                state = loaded;
                stateLoaded = true;
                syncUserCache();
            } catch (Exception e) {
                Log.w(TAG, "could not read saved data", e);
                return loaded;
            }
        }
        return state;
    }

    private static void markDirty() {
        if (!stateLoaded) return;
        stateVersion++;
        DISK.execute(AniListSyncHelper::flushToDisk);
    }

    private static void flushToDisk() {
        Properties snapshot;
        long version;
        synchronized (AniListSyncHelper.class) {
            if (!stateLoaded || stateVersion == savedVersion) return;
            version = stateVersion;
            snapshot = new Properties();
            snapshot.putAll(state);
        }
        File next = null;
        try {
            File file = file();
            if (snapshot.isEmpty()) {
                new File(file.getPath() + ".tmp").delete();
                if (!file.exists() || file.delete()) {
                    synchronized (AniListSyncHelper.class) {
                        if (version > savedVersion) savedVersion = version;
                    }
                    return;
                }
            }
            next = new File(file.getPath() + ".tmp");
            try (OutputStream out = new FileOutputStream(next)) {
                snapshot.store(out, null);
            }
            if (!next.renameTo(file)) throw new IOException("rename failed");
            synchronized (AniListSyncHelper.class) {
                if (version > savedVersion) savedVersion = version;
            }
        } catch (Exception e) {
            if (next != null) next.delete();
            Log.w(TAG, "could not save data", e);
        }
    }

    private static synchronized String get(String key) {
        return state().getProperty(key);
    }

    private static synchronized void put(String key, String value) {
        Properties props = state();
        if (value.equals(props.getProperty(key))) return;
        props.setProperty(key, value);
        syncUserCache();
        markDirty();
    }

    /** Saves sync data, unless the user disconnected while it was being worked out. */
    private static synchronized void record(Map<String, String> values) {
        if (get(TOKEN) == null) return;
        Properties props = state();
        boolean changed = false;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (!entry.getValue().equals(props.getProperty(entry.getKey()))) {
                props.setProperty(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        if (changed) markDirty();
    }

    private static synchronized void finishSynced(Map<String, String> done) {
        if (get(TOKEN) == null) return;
        Properties props = state();
        for (Map.Entry<String, String> entry : done.entrySet()) {
            props.remove(PENDING + entry.getKey());
            props.setProperty(DONE + entry.getKey(), entry.getValue());
        }
        markDirty();
    }

    private static synchronized void dropPending(Collection<String> ids) {
        Properties props = state();
        boolean changed = false;
        for (String id : ids) {
            if (props.remove(PENDING + id) != null) changed = true;
        }
        if (changed) markDirty();
    }

    /** Replaces a season's saved matches atomically without wiping DONE markers. */
    private static synchronized void replaceSeasonMatches(String season, Map<String, String> saved) {
        if (get(TOKEN) == null) return;
        UNMATCHED_SEASONS.remove(season);
        state().remove(SUMMARY + season);
        state().entrySet().removeIf(entry -> ((String) entry.getKey()).startsWith(MATCH)
                && ((String) entry.getValue()).endsWith(":" + season));
        if (saved.isEmpty()) {
            UNMATCHED_SEASONS.put(season, System.currentTimeMillis() + UNMATCHED_SEASON_TTL_MS);
        } else {
            state().putAll(saved);
        }
        markDirty();
    }

    /** Drops the saved matches of a season, so its episodes can sync to another entry. */
    private static synchronized void forgetMatches(String season) {
        if (get(TOKEN) == null) return;
        UNMATCHED_SEASONS.remove(season);
        state().remove(SUMMARY + season);
        state().entrySet().removeIf(entry -> {
            String key = (String) entry.getKey();
            String value = (String) entry.getValue();
            return key.startsWith(MATCH) && value.endsWith(":" + season)
                    || key.startsWith(DONE) && value.equals(season);
        });
        markDirty();
    }

    private static synchronized void remove(String key) {
        if (state().remove(key) != null) {
            syncUserCache();
            markDirty();
        }
    }

    private static synchronized Collection<String> pending() {
        List<String> ids = new ArrayList<>();
        for (String key : state().stringPropertyNames()) {
            if (key.startsWith(PENDING)) ids.add(key.substring(PENDING.length()));
        }
        return ids;
    }

    private static synchronized void connect(String token, String user) {
        // Another account has its own progress.
        if (!user.equals(get(USER))) {
            state().keySet().removeIf(key -> ((String) key).startsWith(DONE)
                    || ((String) key).startsWith(PENDING));
        }
        state().setProperty(TOKEN, token);
        state().setProperty(USER, user);
        syncUserCache();
        retryAt = 0;
        retryDelay = MIN_RETRY_MS;
        markDirty();
    }

    /** Signs out but keeps unsent episodes, for when the token expired. */
    private static void disconnect() {
        remove(TOKEN);
        MAIN.post(AniListLoginActivity::refreshRow);
    }

    /** Signs out and deletes everything saved. */
    static synchronized void deleteAll() {
        UNMATCHED.clear();
        UNMATCHED_SEASONS.clear();
        retryAt = 0;
        retryDelay = MIN_RETRY_MS;
        state = new Properties();
        stateLoaded = true;
        syncUserCache();
        markDirty();
        WORKER.execute(new Job(true, () -> {
            PANELS.clear();
            SEARCHES.clear();
            TITLES.clear();
            limitedUntil = 0;
            aniZipFailures = 0;
            aniZipDisabledUntil = 0;
        }));
    }

    private static void toast(String text) {
        MAIN.post(() -> {
            try {
                Toast.makeText(app(), text, Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Log.w(TAG, "could not show message", e);
            }
        });
    }

    // Crunchyroll service calls.

    private static Object metadata(Object service, String id) throws Exception {
        Object panel = PANELS.get(id);
        if (panel == null) {
            List<?> panels = data(call(service, "getPanels", id, null));
            if (panels.isEmpty()) throw new PermanentSyncException("no panel for " + id);
            panel = panels.get(0);
            PANELS.put(id, panel);
        }
        return get(panel, "getEpisodeMetadata");
    }

    private static Object get(Object target, String getter) throws Exception {
        return target.getClass().getMethod(getter).invoke(target);
    }

    private static List<?> data(Object response) throws Exception {
        return (List<?>) get(response, "getData");
    }

    /** Calls a Kotlin suspend function and blocks until it has a result. */
    private static Object call(Object service, String name, Object... args) throws Exception {
        for (Method method : service.getClass().getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!method.getName().equals(name) || types.length != args.length + 1) continue;

            BlockingQueue<Object> result = new LinkedBlockingQueue<>();
            Class<?> continuationType = types[args.length];
            Object[] callArgs = new Object[types.length];
            System.arraycopy(args, 0, callArgs, 0, args.length);
            callArgs[args.length] = continuation(continuationType, result);

            Object value;
            try {
                value = method.invoke(service, callArgs);
            } catch (InvocationTargetException e) {
                throw new IllegalStateException(name + " threw", e.getCause());
            }
            // Anything but a response means COROUTINE_SUSPENDED: wait for resumeWith.
            if (!isResponse(value)) value = result.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!isResponse(value)) throw new IllegalStateException(name + " returned " + value);
            return value;
        }
        throw new NoSuchMethodException(name);
    }

    private static boolean isResponse(Object value) {
        return value != null && value.getClass().getSimpleName().equals("ContentApiResponse");
    }

    /** Continuation is obfuscated in the app, so implement it by method name. */
    private static Object continuation(Class<?> type, BlockingQueue<Object> result) throws Exception {
        Object context = emptyContext(type.getMethod("getContext").getReturnType());
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getContext":
                    return context;
                case "resumeWith":
                    result.add(args[0] == null ? "null" : args[0]);
                    return null;
                default:
                    return objectMethod(proxy, method, args);
            }
        });
    }

    /** Behaves like EmptyCoroutineContext. */
    private static Object emptyContext(Class<?> type) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "fold":
                case "plus":
                    return args[0];
                case "get":
                    return null;
                case "minusKey":
                    return proxy;
                default:
                    return objectMethod(proxy, method, args);
            }
        });
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == args[0];
            case "toString":
                return TAG;
            default:
                throw new UnsupportedOperationException(method.getName());
        }
    }
}
