package org.schabi.newpipe.player.subtitle;

import android.content.Context;
import android.net.Uri;
import android.text.Html;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.schabi.newpipe.R;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Translates a YouTube English caption track into Thai and serves the result to ExoPlayer.
 *
 * <p>YouTube's own {@code tlang} translation answers with an abuse page on most networks, so the
 * translation is done client side: the English TTML is downloaded once, neighbouring cues are
 * merged into readable sentences, those sentences are translated in bulk, and the translated
 * track is cached on disk. Cue timings are copied from the English source, so sync is kept.</p>
 *
 * <p>Free translation endpoints throttle by volume, and a half hour video is a lot of text. The
 * service therefore saves its progress after every batch: a job that gets throttled halfway is
 * resumed on the next attempt instead of starting over, and the track that is already translated
 * is served immediately rather than left blank.</p>
 */
public final class ThaiSubtitleService {
    public static final String SCHEME = "newpipe-thai";
    public static final String AUTHORITY = "subs";

    private static final String TAG = ThaiSubtitleService.class.getSimpleName();
    private static final String CACHE_FOLDER = "thai_subs";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    /**
     * Translation endpoints, tried in order for every batch.
     *
     * <p>All three run on the same engine but are counted against separate quotas, so a batch
     * that is refused by one is usually accepted by the next.</p>
     */
    private static final String[] TRANSLATE_ENDPOINTS = {
            "https://translate.googleapis.com/translate_a/single"
                    + "?client=at&dj=1&dt=t&sl=en&tl=th",
            "https://translate.googleapis.com/translate_a/single"
                    + "?client=gtx&dj=1&dt=t&sl=en&tl=th",
            "https://translate.googleapis.com/translate_a/single"
                    + "?client=at&dt=t&sl=en&tl=th",
    };

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;
    private static final int BATCH_CHARS = 5_000;
    private static final int MAX_RANGE_CUES = 100;
    private static final int PARALLEL_REQUESTS = 4;
    private static final long JOB_TIMEOUT_SECONDS = 300;
    private static final int REQUEST_ATTEMPTS = 3;
    private static final int API_ATTEMPTS = 3;
    private static final int API_BACKOFF_MS = 1_200;

    /** Cues closer than this are merged so the translator sees whole sentences. */
    private static final long MERGE_GAP_MS = 400;
    private static final long MERGE_MAX_SPAN_MS = 7_000;
    private static final int MERGE_MAX_CHARS = 160;

    /** Bumped whenever the generated TTML changes shape, to retire old cached tracks. */
    private static final String CAPTION_FORMAT = "words-v2";

    /** How a finished sentence is laid out, in the shape YouTube uses. */
    private static final int CAPTION_LINE_CHARS = 34;
    private static final int CAPTION_MAX_LINES = 2;

    private static final Pattern CUE_PATTERN =
            Pattern.compile("<p\\b([^>]*)>(.*?)</p>", Pattern.DOTALL);
    private static final Pattern ATTRIBUTE_PATTERN =
            Pattern.compile("([a-zA-Z:]+)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern BREAK_PATTERN =
            Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern SPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern MARKER_PATTERN = Pattern.compile("^#{2,}\\s*(\\d+)\\s*#{2,}$");
    private static final Pattern TIME_PATTERN = Pattern.compile(
            "(?:(\\d+):)?(\\d+):(\\d+)(?:[.,](\\d{1,3}))?");

    private static final Map<String, CompletableFuture<byte[]>> JOBS = new ConcurrentHashMap<>();
    private static final Map<String, Track> LIVE = new ConcurrentHashMap<>();
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
            PARALLEL_REQUESTS, runnable -> {
                final Thread thread = new Thread(runnable, "thai-subtitles");
                thread.setDaemon(true);
                return thread;
            });
    /** Runs translation jobs off {@link #EXECUTOR}, which they block on while fanning out. */
    private static final ExecutorService COORDINATOR = Executors.newCachedThreadPool(runnable -> {
        final Thread thread = new Thread(runnable, "thai-subtitles-job");
        thread.setDaemon(true);
        return thread;
    });

    private ThaiSubtitleService() {
    }

    /**
     * Starts (or joins) the translation for the given English caption URL and returns the URI
     * of the translated track, or {@code null} when the URL cannot be translated.
     *
     * <p>The translation runs in the background; the returned URI blocks on first read until the
     * track is ready or the wait budget runs out.</p>
     *
     * @param context    application context used for the on-disk translation cache
     * @param englishUrl signed YouTube timedtext URL of the English caption track
     * @return the private URI that serves the translated track, or {@code null}
     */
    @Nullable
    public static Uri start(@NonNull final Context context, @NonNull final String englishUrl) {
        final String key = cacheKeyOf(englishUrl);
        if (key == null) {
            return null;
        }

        JOBS.computeIfAbsent(key, ignored -> {
            final CompletableFuture<byte[]> future = new CompletableFuture<>();
            // A failed translation must not be remembered forever, otherwise every later resolve
            // of the same video would reuse the failed future.
            future.whenComplete((result, error) -> {
                if (error != null) {
                    JOBS.remove(key, future);
                }
            });
            final File cached = cacheFile(context, key, ".ttml");
            if (cached.isFile()) {
                try {
                    final byte[] bytes = readAll(cached);
                    if (bytes.length > 0) {
                        future.complete(bytes);
                        return future;
                    }
                } catch (final IOException e) {
                    Log.w(TAG, "Cached Thai subtitles unreadable, translating again", e);
                }
            }
            COORDINATOR.execute(() -> {
                try {
                    future.complete(translate(context, key, englishUrl));
                } catch (final Exception e) {
                    Log.w(TAG, "Thai subtitle translation failed", e);
                    future.completeExceptionally(e);
                }
            });
            return future;
        });

        return new Uri.Builder().scheme(SCHEME).authority(AUTHORITY).appendPath(key).build();
    }

    /**
     * Blocks until the translated track for {@code key} is ready and returns its bytes.
     *
     * <p>When the wait budget runs out the track built so far is returned instead of failing, so
     * the viewer sees the translated part of the video while the rest keeps translating in the
     * background.</p>
     *
     * @param key cache key embedded in the URI created by {@link #start(Context, String)}
     * @return the translated TTML bytes
     * @throws IOException when the track is unknown and nothing has been translated yet
     */
    @NonNull
    public static byte[] await(@NonNull final String key) throws IOException {
        final CompletableFuture<byte[]> future = JOBS.get(key);
        if (future == null) {
            throw new IOException("No Thai subtitle job for " + key);
        }
        try {
            return future.get(JOB_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (final Exception e) {
            final Track live = LIVE.get(key);
            if (live != null) {
                final byte[] partial = live.toTtml();
                if (partial.length > 0) {
                    Log.i(TAG, "Serving " + live.progress()
                            + " of the Thai track while it finishes");
                    return partial;
                }
            }
            throw new IOException("Thai subtitle translation unavailable", e);
        }
    }

    /**
     * Tells whether a URI is served by this service.
     *
     * @param uri the URI to test
     * @return {@code true} when the URI points at a translated track
     */
    public static boolean isThaiUri(@NonNull final Uri uri) {
        return SCHEME.equals(uri.getScheme());
    }

    @NonNull
    private static byte[] translate(@NonNull final Context context,
                                    @NonNull final String key,
                                    @NonNull final String englishUrl) throws IOException {
        final long startedAt = System.currentTimeMillis();
        final String ttml = fetchText(englishUrl);
        final List<Cue> cues = parseCues(ttml);
        if (cues.isEmpty()) {
            throw new IOException("No cues in the English caption track");
        }

        final Track track = new Track(cues);
        track.setApiBase(context.getString(R.string.thai_subs_api_endpoint).trim());
        track.setApiToken(context.getString(R.string.thai_subs_api_token).trim());
        LIVE.put(key, track);
        try {
            final File progressFile = cacheFile(context, key, ".progress");
            track.restore(progressFile);
            Log.d(TAG, "Thai captions: " + track.progress() + " of " + cues.size()
                    + " already translated, " + (cues.size() - track.translatedCount())
                    + " to go");

            translatePending(track, progressFile);
            track.writeProgress(progressFile);

            final byte[] bytes = track.toTtml();
            if (track.translatedCount() < cues.size()) {
                // A throttled run must not be cached as if it were finished, otherwise the
                // missing half would never be translated on a later attempt.
                Log.w(TAG, "Thai captions incomplete: " + track.progress()
                        + ", keeping progress for the next attempt");
                return bytes;
            }
            writeAll(cacheFile(context, key, ".ttml"), bytes);
            Log.d(TAG, "Thai captions ready in "
                    + (System.currentTimeMillis() - startedAt) + " ms");
            return bytes;
        } finally {
            LIVE.remove(key, track);
        }
    }

    private static void translatePending(@NonNull final Track track,
                                         @NonNull final File progressFile) {
        final List<int[]> ranges = splitIntoRanges(track.cues());
        final List<CompletableFuture<Void>> pending = new ArrayList<>(ranges.size());
        for (final int[] range : ranges) {
            if (!track.hasPending(range[0], range[1])) {
                continue;
            }
            pending.add(CompletableFuture.runAsync(() -> {
                try {
                    translateRange(track, range[0], range[1]);
                    track.writeProgress(progressFile);
                } catch (final Exception e) {
                    Log.w(TAG, "Thai caption batch " + range[0] + "-" + range[1] + " failed", e);
                }
            }, EXECUTOR));
        }
        CompletableFuture.allOf(pending.toArray(new CompletableFuture[0])).join();
    }

    @NonNull
    private static List<int[]> splitIntoRanges(@NonNull final List<Cue> cues) {
        final List<int[]> ranges = new ArrayList<>();
        int start = 0;
        int chars = 0;
        for (int i = 0; i < cues.size(); i++) {
            final int length = cues.get(i).text.length() + 12;
            // The segment cap matches the limit of the translation API, so one range is always
            // one request no matter which path answers it.
            final boolean full = chars + length > BATCH_CHARS || i - start >= MAX_RANGE_CUES;
            if (i > start && full) {
                ranges.add(new int[]{start, i});
                start = i;
                chars = 0;
            }
            chars += length;
        }
        if (start < cues.size()) {
            ranges.add(new int[]{start, cues.size()});
        }
        return ranges;
    }

    /**
     * Translates one range through the configured translation API.
     *
     * <p>The service keeps the cache and rotates engines server side, which is what keeps a
     * long video from tripping the per address limits that the public endpoints apply to a
     * phone.</p>
     *
     * @param track the track being translated
     * @param from  first cue of the range
     * @param to    cue after the last one
     * @return {@code true} when every cue of the range was filled
     * @throws IOException when the API cannot be reached or answers with an error
     */
    private static boolean translateViaApi(@NonNull final Track track,
                                           final int from,
                                           final int to) throws IOException {
        if (track.apiUnavailable()) {
            // One dead API for a 42 batch job means 42 three attempt stalls before every
            // fallback. After it fails here it is skipped for the rest of the job.
            return false;
        }
        final byte[] body = buildApiRequest(track, from, to);
        IOException last = null;
        for (int attempt = 1; attempt <= API_ATTEMPTS; attempt++) {
            try {
                return translateViaApiOnce(track, from, to, body);
            } catch (final ApiRejection rejection) {
                throw rejection;
            } catch (final IOException error) {
                last = error;
                Log.w(TAG, "Translation API attempt " + attempt + " failed: "
                        + error.getMessage());
                if (attempt < API_ATTEMPTS) {
                    sleepQuietly((long) API_BACKOFF_MS * attempt);
                }
            }
        }
        track.markApiUnavailable();
        throw last == null ? new IOException("Translation API unavailable") : last;
    }

    @NonNull
    private static byte[] buildApiRequest(@NonNull final Track track,
                                          final int from,
                                          final int to) throws IOException {
        final JSONArray segments = new JSONArray();
        for (int i = from; i < to; i++) {
            segments.put(track.cues().get(i).text);
        }
        final JSONObject request = new JSONObject();
        try {
            request.put("q", segments);
            request.put("to", "th");
        } catch (final JSONException e) {
            throw new IOException("Could not build the translation request", e);
        }
        return request.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static boolean translateViaApiOnce(@NonNull final Track track,
                                               final int from,
                                               final int to,
                                               @NonNull final byte[] body)
            throws IOException {
        final HttpURLConnection connection = openConnection(track.apiBase(), "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        if (!track.apiToken().isEmpty()) {
            connection.setRequestProperty("Authorization", "Bearer " + track.apiToken());
        }
        try {
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            final int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                // A cold host answers 502 through its proxy; a 4xx means the request itself is
                // wrong and repeating it would only waste the viewer's time.
                final String reason = "Translation API answered with HTTP " + code;
                if (code >= 400 && code < 500 && code != 408 && code != 429) {
                    throw new ApiRejection(reason);
                }
                throw new IOException(reason);
            }
            try (InputStream input = connection.getInputStream()) {
                return applyApiResponse(track.cues(), from, to, readStream(input));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void sleepQuietly(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** A request the API will never accept, so retrying it is pointless. */
    private static final class ApiRejection extends IOException {
        private static final long serialVersionUID = 1L;

        private ApiRejection(@NonNull final String message) {
            super(message);
        }
    }

    private static boolean applyApiResponse(@NonNull final List<Cue> cues,
                                            final int from,
                                            final int to,
                                            @NonNull final String payload) throws IOException {
        try {
            final JSONArray translations = new JSONObject(payload).optJSONArray("t");
            if (translations == null || translations.length() != to - from) {
                return false;
            }
            int filled = 0;
            for (int i = 0; i < translations.length(); i++) {
                final String value = translations.optString(i, "").trim();
                if (value.isEmpty()) {
                    continue;
                }
                cues.get(from + i).translated = SPACE_PATTERN.matcher(value).replaceAll(" ");
                filled++;
            }
            return filled == translations.length();
        } catch (final JSONException e) {
            throw new IOException("Malformed translation API response", e);
        }
    }

    private static void translateRange(@NonNull final Track track,
                                       final int from,
                                       final int to) throws IOException {
        if (!track.apiBase().isEmpty()) {
            try {
                if (translateViaApi(track, from, to)) {
                    return;
                }
                Log.w(TAG, "Translation API returned an incomplete batch, using the fallback");
            } catch (final IOException e) {
                Log.w(TAG, "Translation API unavailable, using the fallback", e);
            }
        }

        final StringBuilder payload = new StringBuilder(BATCH_CHARS + 512);
        for (int i = from; i < to; i++) {
            payload.append("###").append(i).append("###\n")
                    .append(track.cues().get(i).text).append('\n');
        }
        final String marked = payload.toString();

        IOException lastError = null;
        for (int attempt = 0; attempt < REQUEST_ATTEMPTS; attempt++) {
            for (final String endpoint : TRANSLATE_ENDPOINTS) {
                try {
                    final String response = postTranslation(endpoint, marked);
                    if (applyResponse(track.cues(), from, to, response)) {
                        return;
                    }
                } catch (final IOException e) {
                    lastError = e;
                }
            }
            if (attempt + 1 < REQUEST_ATTEMPTS) {
                try {
                    Thread.sleep(800L * (attempt + 1));
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while translating", interrupted);
                }
            }
        }
        throw lastError == null ? new IOException("Caption batch produced no text") : lastError;
    }

    /**
     * Fills the cue translations from one translation response.
     *
     * <p>The numbered markers sent with every sentence come back as their own response segments,
     * so the sentence that follows a marker is appended to the cue that marker names. That keeps
     * the mapping correct even when the engine splits or joins sentences on its own.</p>
     */
    private static boolean applyResponse(@NonNull final List<Cue> cues,
                                         final int from,
                                         final int to,
                                         @NonNull final String payload) {
        final List<String> pieces = extractSegments(payload);
        if (pieces.isEmpty()) {
            return false;
        }

        int current = -1;
        int filled = 0;
        final StringBuilder accumulator = new StringBuilder();
        for (final String piece : pieces) {
            final Matcher marker = MARKER_PATTERN.matcher(piece.trim());
            if (marker.matches()) {
                filled += store(cues, current, from, to, accumulator);
                accumulator.setLength(0);
                current = Integer.parseInt(marker.group(1));
            } else if (current >= 0) {
                accumulator.append(piece);
            }
        }
        filled += store(cues, current, from, to, accumulator);
        return filled > 0;
    }

    private static int store(@NonNull final List<Cue> cues,
                             final int index,
                             final int from,
                             final int to,
                             @NonNull final StringBuilder accumulator) {
        if (index < from || index >= to || index >= cues.size()) {
            return 0;
        }
        final String value = SPACE_PATTERN.matcher(accumulator.toString()).replaceAll(" ").trim();
        if (value.isEmpty()) {
            return 0;
        }
        cues.get(index).translated = value;
        return 1;
    }

    /**
     * Pulls the translated text segments out of either response shape.
     *
     * <p>The {@code dj=1} shape carries a {@code sentences} array with a {@code trans} field per
     * entry; the older shape is a nested array whose first element holds the same segments.</p>
     */
    @NonNull
    private static List<String> extractSegments(@NonNull final String payload) {
        final List<String> segments = new ArrayList<>();
        final String trimmed = payload.trim();
        if (trimmed.startsWith("{")) {
            try {
                final JSONArray sentences = new JSONObject(trimmed).optJSONArray("sentences");
                if (sentences == null) {
                    return segments;
                }
                for (int i = 0; i < sentences.length(); i++) {
                    final JSONObject sentence = sentences.optJSONObject(i);
                    if (sentence == null) {
                        continue;
                    }
                    final String text = sentence.optString("trans", "");
                    if (!text.isEmpty()) {
                        segments.add(text);
                    }
                }
            } catch (final JSONException e) {
                Log.w(TAG, "Malformed translation document", e);
            }
            return segments;
        }

        try {
            final JSONArray root = new JSONArray(trimmed);
            final JSONArray lines = root.optJSONArray(0);
            if (lines == null) {
                return segments;
            }
            for (int i = 0; i < lines.length(); i++) {
                final JSONArray line = lines.optJSONArray(i);
                if (line == null) {
                    continue;
                }
                final String text = line.optString(0, "");
                if (!text.isEmpty()) {
                    segments.add(text);
                }
            }
        } catch (final JSONException e) {
            Log.w(TAG, "Malformed translation array", e);
        }
        return segments;
    }

    @NonNull
    private static String postTranslation(@NonNull final String endpoint,
                                          @NonNull final String text) throws IOException {
        final HttpURLConnection connection = openConnection(endpoint, "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type",
                "application/x-www-form-urlencoded; charset=UTF-8");
        final byte[] body = ("q=" + URLEncoder.encode(text, "UTF-8"))
                .getBytes(StandardCharsets.UTF_8);
        try {
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            final int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("Translation request failed with HTTP " + code);
            }
            try (InputStream input = connection.getInputStream()) {
                return readStream(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    @NonNull
    private static String fetchText(@NonNull final String url) throws IOException {
        final HttpURLConnection connection = openConnection(url, "GET");
        try {
            final int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("Caption request failed with HTTP " + code);
            }
            try (InputStream input = connection.getInputStream()) {
                return readStream(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    @NonNull
    private static HttpURLConnection openConnection(@NonNull final String url,
                                                    @NonNull final String method)
            throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Accept", "*/*");
        return connection;
    }

    @SuppressWarnings("deprecation")
    @NonNull
    private static List<Cue> parseCues(@NonNull final String ttml) {
        final List<Cue> cues = new ArrayList<>();
        final Matcher matcher = CUE_PATTERN.matcher(ttml);
        while (matcher.find()) {
            final String attributes = matcher.group(1);
            final String begin = attributeOf(attributes, "begin");
            final String end = attributeOf(attributes, "end");
            if (begin == null || end == null) {
                continue;
            }
            final long beginMs = parseTimeMs(begin);
            final long endMs = parseTimeMs(end);
            if (beginMs < 0 || endMs <= beginMs) {
                continue;
            }

            String text = BREAK_PATTERN.matcher(matcher.group(2)).replaceAll(" ");
            text = TAG_PATTERN.matcher(text).replaceAll("");
            // Html.fromHtml(String, int) is API 24; the app supports API 23, so the deprecated
            // single-argument overload is the one that runs everywhere.
            text = Html.fromHtml(text).toString();
            text = SPACE_PATTERN.matcher(text).replaceAll(" ").trim();
            if (text.isEmpty()) {
                continue;
            }
            cues.add(new Cue(begin, end, beginMs, endMs, text));
        }
        return mergeIntoReadableSentences(cues);
    }

    /**
     * Merges neighbouring cues into full sentences.
     *
     * <p>Auto generated captions are cut every couple of seconds, often mid clause. Sending one
     * cue per request makes the translator guess at the missing half of the sentence and the
     * Thai result reads like a word by word gloss. Merging the cues first keeps the sentence in
     * one piece, which is what makes the Thai sound like Thai.</p>
     */
    @NonNull
    private static List<Cue> mergeIntoReadableSentences(@NonNull final List<Cue> cues) {
        final List<Cue> merged = new ArrayList<>(cues.size());
        Cue current = null;
        for (final Cue cue : cues) {
            if (current == null) {
                current = cue.copy();
                continue;
            }
            // Rolling captions repeat the previous line and start before it ends, so only
            // cues that follow each other without overlap are joined into one sentence.
            final boolean adjacent = cue.beginMs >= current.endMs
                    && cue.beginMs - current.endMs <= MERGE_GAP_MS;
            final boolean fitsSpan = cue.endMs - current.beginMs <= MERGE_MAX_SPAN_MS;
            final boolean fitsText = current.text.length() + cue.text.length() + 1
                    <= MERGE_MAX_CHARS;
            if (adjacent && fitsSpan && fitsText) {
                current.text = current.text + " " + cue.text;
                current.end = cue.end;
                current.endMs = cue.endMs;
            } else {
                merged.add(current);
                current = cue.copy();
            }
        }
        if (current != null) {
            merged.add(current);
        }
        // Overlaps are kept on purpose: they are how YouTube's rolling captions work, where a
        // line stays on screen while the next one is already being spoken.
        return merged;
    }

    @Nullable
    private static String attributeOf(@NonNull final String attributes,
                                      @NonNull final String name) {
        final Matcher matcher = ATTRIBUTE_PATTERN.matcher(attributes);
        while (matcher.find()) {
            if (name.equals(matcher.group(1))) {
                return matcher.group(2);
            }
        }
        return null;
    }

    private static long parseTimeMs(@NonNull final String value) {
        final Matcher matcher = TIME_PATTERN.matcher(value.trim());
        if (!matcher.matches()) {
            return -1;
        }
        long total = 0;
        if (matcher.group(1) != null) {
            total += Long.parseLong(matcher.group(1)) * 3_600_000L;
        }
        total += Long.parseLong(matcher.group(2)) * 60_000L;
        total += Long.parseLong(matcher.group(3)) * 1_000L;
        if (matcher.group(4) != null) {
            final String fraction = (matcher.group(4) + "00").substring(0, 3);
            total += Long.parseLong(fraction);
        }
        return total;
    }

    /**
     * Builds the caption file the player reads.
     *
     * <p>Auto generated tracks are rolling captions: every line is spoken during the time until
     * the next line starts, but stays on screen until the line after that arrives. The output
     * reproduces that: while a line is being spoken the finished line above it stays visible,
     * and the new line builds up word by word underneath. Lines that do not roll are shown on
     * their own for their exact own time.</p>
     *
     * @param cues           the translated cues, in order
     * @param onlyTranslated when {@code true}, cues without Thai are left out
     * @return a TTML document
     */
    @NonNull
    private static String buildTtml(@NonNull final List<Cue> cues,
                                    final boolean onlyTranslated) {
        final StringBuilder out = new StringBuilder(4_096);
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
                .append("<tt xmlns=\"http://www.w3.org/ns/ttml\" ")
                .append("xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" xml:lang=\"th\">\n")
                .append("<head><styling><style xml:id=\"caption\" tts:textAlign=\"center\" ")
                .append("tts:fontFamily=\"sansSerif\"/>")
                .append("</styling></head>\n")
                .append("<body style=\"caption\"><div>\n");
        final CueWriter writer = new CueWriter(out);
        int previousIndex = -1;
        for (int i = 0; i < cues.size(); i++) {
            final Cue cue = cues.get(i);
            if (onlyTranslated && cue.translated.isEmpty()) {
                continue;
            }
            final Cue next = nextRenderedCue(cues, i + 1, onlyTranslated);
            final Cue previous = previousIndex < 0 ? null : cues.get(previousIndex);
            previousIndex = i;

            final long start = cue.beginMs;
            // A rolling line is spoken only until the next line starts; a plain line is spoken
            // for its whole own time.
            final long end = next == null ? cue.endMs : Math.min(cue.endMs, next.beginMs);
            if (end <= start) {
                continue;
            }

            final String upper;
            final long upperUntil;
            if (previous != null && previous.endMs > start) {
                upper = singleLine(renderText(previous));
                upperUntil = previous.endMs;
            } else {
                upper = null;
                upperUntil = start;
            }
            appendReveal(writer, start, end, upper, upperUntil, renderText(cue));
        }
        writer.flush();
        out.append("</div></body></tt>\n");
        return out.toString();
    }

    @Nullable
    private static Cue nextRenderedCue(@NonNull final List<Cue> cues,
                                       final int fromIndex,
                                       final boolean onlyTranslated) {
        for (int i = fromIndex; i < cues.size(); i++) {
            if (!onlyTranslated || !cues.get(i).translated.isEmpty()) {
                return cues.get(i);
            }
        }
        return null;
    }

    @NonNull
    private static String renderText(@NonNull final Cue cue) {
        return cue.translated.isEmpty() ? cue.text : cue.translated;
    }

    @NonNull
    private static String singleLine(@NonNull final String text) {
        return SPACE_PATTERN.matcher(text).replaceAll(" ").trim();
    }

    /**
     * Writes the cues that reveal one caption line word by word.
     *
     * <p>Every word boundary closes one step and that step carries all the words spoken so far,
     * so the line builds up as the voice speaks it. When {@code upper} is set the finished line
     * above stays visible until {@code upperUntil}, which is the rolling two line caption
     * YouTube shows. Once a line outgrows two caption rows only the newest block is shown.</p>
     *
     * @param writer     destination for the finished cues
     * @param startMs    when this line starts being spoken
     * @param endMs      when this line stops being spoken
     * @param upper      finished line shown above this one, or {@code null}
     * @param upperUntil when that upper line leaves the screen
     * @param text       the line to show, already in the target language
     */
    private static void appendReveal(@NonNull final CueWriter writer,
                                     final long startMs,
                                     final long endMs,
                                     @Nullable final String upper,
                                     final long upperUntil,
                                     @NonNull final String text) {
        final List<Integer> ends = wordEnds(text);
        if (ends.isEmpty() || endMs <= startMs) {
            return;
        }
        final long span = endMs - startMs;
        final int total = Math.max(1, ends.get(ends.size() - 1));
        long from = startMs;
        for (int i = 0; i < ends.size(); i++) {
            final int end = ends.get(i);
            final long to = i == ends.size() - 1
                    ? endMs
                    : startMs + span * end / total;
            if (to <= from) {
                continue;
            }
            if (upper != null && from < upperUntil) {
                final long headTo = Math.min(to, upperUntil);
                writer.add(from, headTo, upper + "\n" + lowerPrefix(text, end));
                if (to > headTo) {
                    final String block = captionAt(text, end);
                    if (!block.isEmpty()) {
                        writer.add(headTo, to, block);
                    }
                }
            } else {
                final String block = captionAt(text, end);
                if (!block.isEmpty()) {
                    writer.add(from, to, block);
                }
            }
            from = to;
        }
    }

    /**
     * Returns the caption block shown when the sentence has been spoken up to {@code end}.
     *
     * @param text the whole sentence
     * @param end  character offset in {@code text} of the last spoken word
     * @return the newest block of at most {@link #CAPTION_MAX_LINES} lines
     */
    @NonNull
    private static String captionAt(@NonNull final String text, final int end) {
        final String prefix = lowerPrefix(text, end);
        if (prefix.isEmpty()) {
            return "";
        }
        final List<String> blocks = splitForDisplay(prefix);
        return blocks.isEmpty() ? "" : blocks.get(blocks.size() - 1);
    }

    @NonNull
    private static String lowerPrefix(@NonNull final String text, final int end) {
        return SPACE_PATTERN.matcher(
                text.substring(0, Math.min(end, text.length()))).replaceAll(" ").trim();
    }

    /**
     * Locates the end of every word in a caption sentence.
     *
     * <p>Thai is written without spaces between words, so splitting on spaces would put the
     * whole sentence on one step. {@link BreakIterator} segments Thai using the dictionary
     * rules and still separates Latin words and punctuation at the right places.</p>
     *
     * @param text the caption sentence
     * @return the end offset of every non-blank word, in reading order
     */
    @NonNull
    private static List<Integer> wordEnds(@NonNull final String text) {
        final BreakIterator breaker =
                BreakIterator.getWordInstance(Locale.forLanguageTag("th-TH"));
        breaker.setText(text);
        final List<Integer> ends = new ArrayList<>();
        int start = breaker.first();
        for (int end = breaker.next(); end != BreakIterator.DONE;
             start = end, end = breaker.next()) {
            if (end > start && !text.substring(start, end).trim().isEmpty()) {
                ends.add(end);
            }
        }
        return ends;
    }

    /**
     * Cuts a sentence into caption blocks of at most {@link #CAPTION_MAX_LINES} lines.
     *
     * @param text the sentence to cut
     * @return the blocks, each with explicit line breaks, in reading order
     */
    @NonNull
    private static List<String> splitForDisplay(@NonNull final String text) {
        final List<String> lines = wrapLines(text);
        final List<String> blocks = new ArrayList<>((lines.size() + 1) / CAPTION_MAX_LINES);
        for (int i = 0; i < lines.size(); i += CAPTION_MAX_LINES) {
            final int stop = Math.min(lines.size(), i + CAPTION_MAX_LINES);
            final StringBuilder block = new StringBuilder();
            for (int line = i; line < stop; line++) {
                if (line > i) {
                    block.append('\n');
                }
                block.append(lines.get(line));
            }
            blocks.add(block.toString());
        }
        return blocks;
    }

    /**
     * Breaks a sentence into lines no longer than {@link #CAPTION_LINE_CHARS}.
     *
     * <p>Thai does not separate words with spaces, so a line break mostly lands wherever the
     * limit falls. It is moved back off a combining mark, because a vowel or tone mark has to
     * stay with the character it belongs to or the line renders as a row of stray signs.</p>
     *
     * @param text the sentence to break
     * @return the lines, in reading order
     */
    @NonNull
    private static List<String> wrapLines(@NonNull final String text) {
        final String flat = SPACE_PATTERN.matcher(text).replaceAll(" ").trim();
        final List<String> lines = new ArrayList<>();
        int start = 0;
        while (start < flat.length()) {
            if (flat.length() - start <= CAPTION_LINE_CHARS) {
                lines.add(flat.substring(start));
                break;
            }
            final int limit = start + CAPTION_LINE_CHARS;
            int cut = flat.lastIndexOf(' ', limit);
            if (cut <= start + CAPTION_LINE_CHARS / 2) {
                cut = limit;
            }
            while (cut > start + 1 && isThaiMark(flat.charAt(cut))) {
                cut--;
            }
            final String line = flat.substring(start, cut).trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
            start = cut;
            while (start < flat.length() && flat.charAt(start) == ' ') {
                start++;
            }
        }
        return lines;
    }

    /**
     * Tells whether a character has to stay attached to the one before it.
     *
     * @param character the character to test
     * @return {@code true} for a Thai vowel, tone mark or repetition mark
     */
    private static boolean isThaiMark(final char character) {
        return character == '\u0e31'
                || (character >= '\u0e34' && character <= '\u0e3a')
                || (character >= '\u0e47' && character <= '\u0e4e')
                || character == '\u0e46';
    }

    @NonNull
    private static String formatTime(final long millis) {
        final long total = Math.max(0, millis);
        return String.format(Locale.US, "%02d:%02d:%02d.%03d",
                total / 3_600_000L,
                total / 60_000L % 60,
                total / 1_000L % 60,
                total % 1_000L);
    }

    @NonNull
    private static String escape(@NonNull final String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    @Nullable
    private static String cacheKeyOf(@NonNull final String url) {
        final Uri uri = Uri.parse(url);
        final String videoId = uri.getQueryParameter("v");
        if (videoId == null || videoId.isEmpty()) {
            return null;
        }
        final String language = uri.getQueryParameter("lang");
        final String kind = uri.getQueryParameter("kind");
        final String raw = videoId + "|" + (language == null ? "" : language)
                + "|" + (kind == null ? "" : kind) + "|" + CAPTION_FORMAT;
        return sha1(raw).substring(0, 20);
    }

    @NonNull
    private static String sha1(@NonNull final String value) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-1");
            final byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(hash.length * 2);
            for (final byte b : hash) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    @NonNull
    private static File cacheFile(@NonNull final Context context,
                                  @NonNull final String key,
                                  @NonNull final String suffix) {
        final File dir = new File(context.getCacheDir(), CACHE_FOLDER);
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "Could not create Thai subtitle cache folder");
        }
        return new File(dir, key + suffix);
    }

    @NonNull
    private static byte[] readAll(@NonNull final File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            return readBytes(input);
        }
    }

    private static void writeAll(@NonNull final File file, @NonNull final byte[] bytes) {
        try (OutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
        } catch (final IOException e) {
            Log.w(TAG, "Could not cache Thai subtitles", e);
        }
    }

    @NonNull
    private static String readStream(@NonNull final InputStream input) throws IOException {
        return new String(readBytes(input), StandardCharsets.UTF_8);
    }

    @NonNull
    private static byte[] readBytes(@NonNull final InputStream input) throws IOException {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream(8_192);
        final byte[] chunk = new byte[8_192];
        int read;
        while ((read = input.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    /**
     * The cues of one video plus the translations collected so far.
     *
     * <p>Progress is written after every batch, so a job that is throttled can pick up where it
     * stopped instead of paying for the same text twice.</p>
     */
    private static final class Track {
        private final List<Cue> cues;
        private final Object writeLock = new Object();
        private volatile String apiBase = "";
        private volatile boolean apiUnavailable;
        private volatile String apiToken = "";

        private Track(@NonNull final List<Cue> cues) {
            this.cues = cues;
        }

        @NonNull
        private String apiBase() {
            return apiBase;
        }

        private void setApiBase(@NonNull final String value) {
            apiBase = value;
        }

        @NonNull
        private String apiToken() {
            return apiToken;
        }

        private void setApiToken(@NonNull final String value) {
            apiToken = value;
        }

        private boolean apiUnavailable() {
            return apiUnavailable;
        }

        private void markApiUnavailable() {
            apiUnavailable = true;
        }

        @NonNull
        private List<Cue> cues() {
            return cues;
        }

        private boolean hasPending(final int from, final int to) {
            for (int i = from; i < to; i++) {
                if (cues.get(i).translated.isEmpty()) {
                    return true;
                }
            }
            return false;
        }

        private int translatedCount() {
            int count = 0;
            for (final Cue cue : cues) {
                if (!cue.translated.isEmpty()) {
                    count++;
                }
            }
            return count;
        }

        @NonNull
        private String progress() {
            return translatedCount() + "/" + cues.size();
        }

        private void restore(@NonNull final File file) {
            if (!file.isFile()) {
                return;
            }
            try (InputStream input = new FileInputStream(file)) {
                final JSONObject root = new JSONObject(readStream(input));
                final JSONArray values = root.optJSONArray("translations");
                if (values == null || values.length() != cues.size()) {
                    return;
                }
                for (int i = 0; i < values.length(); i++) {
                    final String value = values.optString(i, "");
                    if (!value.isEmpty()) {
                        cues.get(i).translated = value;
                    }
                }
            } catch (final IOException | JSONException e) {
                Log.w(TAG, "Thai caption progress unreadable, starting over", e);
            }
        }

        private void writeProgress(@NonNull final File file) {
            final JSONArray values = new JSONArray();
            for (final Cue cue : cues) {
                values.put(cue.translated);
            }
            final JSONObject root = new JSONObject();
            try {
                root.put("version", 1);
                root.put("translations", values);
            } catch (final JSONException e) {
                Log.w(TAG, "Could not serialize Thai caption progress", e);
                return;
            }
            synchronized (writeLock) {
                writeAll(file, root.toString().getBytes(StandardCharsets.UTF_8));
            }
        }

        @NonNull
        private byte[] toTtml() {
            return buildTtml(cues, false).getBytes(StandardCharsets.UTF_8);
        }
    }

    /** Collects the timed caption blocks and writes them out as {@code <p>} elements. */
    private static final class CueWriter {
        private final StringBuilder out;
        private long from = -1;
        private long to = -1;
        @Nullable
        private String shown;

        private CueWriter(@NonNull final StringBuilder out) {
            this.out = out;
        }

        private void add(final long start, final long end, @NonNull final String text) {
            if (end <= start || text.isEmpty()) {
                return;
            }
            if (text.equals(shown) && start <= to) {
                to = Math.max(to, end);
                return;
            }
            flush();
            from = start;
            to = end;
            shown = text;
        }

        private void flush() {
            if (shown == null) {
                return;
            }
            out.append("<p begin=\"").append(formatTime(from))
                    .append("\" end=\"").append(formatTime(to))
                    .append("\">")
                    .append(escape(shown).replace("\n", "<br/>"))
                    .append("</p>\n");
            shown = null;
            from = -1;
            to = -1;
        }
    }

    private static final class Cue {
        private final String begin;
        private String end;
        private final long beginMs;
        private long endMs;
        private String text;
        private String translated = "";

        private Cue(@NonNull final String begin,
                    @NonNull final String end,
                    final long beginMs,
                    final long endMs,
                    @NonNull final String text) {
            this.begin = begin;
            this.end = end;
            this.beginMs = beginMs;
            this.endMs = endMs;
            this.text = text;
        }

        @NonNull
        private Cue copy() {
            return new Cue(begin, end, beginMs, endMs, text);
        }
    }
}
