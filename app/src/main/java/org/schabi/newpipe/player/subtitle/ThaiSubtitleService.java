package org.schabi.newpipe.player.subtitle;

import android.content.Context;
import android.net.Uri;
import android.text.Html;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;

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
 * <p>YouTube's own {@code tlang} translation is rate limited for many networks, so the
 * translation is done client side: the English TTML is downloaded once, every cue is sent to
 * Google Translate, and the translated track is cached on disk. The English track is never
 * modified and the cue timings are copied verbatim, so subtitle sync is preserved.</p>
 */
public final class ThaiSubtitleService {
    public static final String SCHEME = "newpipe-thai";
    public static final String AUTHORITY = "subs";

    private static final String TAG = ThaiSubtitleService.class.getSimpleName();
    private static final String CACHE_FOLDER = "thai_subs";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String TRANSLATE_ENDPOINT =
            "https://translate.googleapis.com/translate_a/single"
                    + "?client=gtx&sl=en&tl=th&dt=t";

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int BATCH_CUES = 12;
    private static final int BATCH_CHARS = 1_400;
    private static final int PARALLEL_REQUESTS = 3;
    private static final long JOB_TIMEOUT_SECONDS = 120;

    private static final Pattern CUE_PATTERN =
            Pattern.compile("<p\\b([^>]*)>(.*?)</p>", Pattern.DOTALL);
    private static final Pattern ATTRIBUTE_PATTERN =
            Pattern.compile("([a-zA-Z:]+)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern BREAK_PATTERN =
            Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern MARKER_PATTERN = Pattern.compile("#{2,}\\s*(\\d+)\\s*#{2,}");

    private static final Map<String, CompletableFuture<byte[]>> JOBS = new ConcurrentHashMap<>();
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
            PARALLEL_REQUESTS, runnable -> {
                final Thread thread = new Thread(runnable, "thai-subtitles");
                thread.setDaemon(true);
                return thread;
            });

    private ThaiSubtitleService() {
    }

    /**
     * Starts (or joins) the translation for the given English caption URL and returns the URI
     * of the translated track, or {@code null} when the URL cannot be translated.
     *
     * @param context     application context used for the on-disk translation cache
     * @param englishUrl  signed YouTube timedtext URL of the English caption track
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
            final File cached = cacheFile(context, key);
            if (cached.isFile()) {
                try {
                    future.complete(readAll(cached));
                    return future;
                } catch (final IOException e) {
                    Log.w(TAG, "Cached Thai subtitles unreadable, translating again", e);
                }
            }
            EXECUTOR.execute(() -> {
                try {
                    future.complete(translate(englishUrl, cached));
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
     * @param key cache key embedded in the URI created by {@link #start(Context, String)}
     * @return the translated TTML bytes
     * @throws IOException when the track is unknown, failed or took too long.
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
            throw new IOException("Thai subtitle translation unavailable", e);
        }
    }

    public static boolean isThaiUri(@NonNull final Uri uri) {
        return SCHEME.equals(uri.getScheme());
    }

    @NonNull
    private static byte[] translate(@NonNull final String englishUrl,
                                    @NonNull final File cacheFile) throws IOException {
        final String ttml = fetchText(englishUrl);
        final List<Cue> cues = parseCues(ttml);
        if (cues.isEmpty()) {
            throw new IOException("No cues in the English caption track");
        }

        final List<List<Cue>> batches = splitIntoBatches(cues);
        final List<CompletableFuture<Void>> pending = new ArrayList<>(batches.size());
        for (final List<Cue> batch : batches) {
            pending.add(CompletableFuture.runAsync(() -> translateBatch(batch), EXECUTOR));
        }
        CompletableFuture.allOf(pending.toArray(new CompletableFuture[0])).join();

        final byte[] bytes = buildTtml(cues).getBytes(StandardCharsets.UTF_8);
        writeAll(cacheFile, bytes);
        return bytes;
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

            String text = BREAK_PATTERN.matcher(matcher.group(2)).replaceAll("\n");
            text = TAG_PATTERN.matcher(text).replaceAll("");
            // Html.fromHtml(String, int) is API 24; the app supports API 23, so the deprecated
            // single-argument overload is the one that runs everywhere.
            text = Html.fromHtml(text).toString().trim();
            if (text.isEmpty()) {
                continue;
            }
            cues.add(new Cue(begin, end, text));
        }
        return cues;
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

    @NonNull
    private static List<List<Cue>> splitIntoBatches(@NonNull final List<Cue> cues) {
        final List<List<Cue>> batches = new ArrayList<>();
        List<Cue> current = new ArrayList<>();
        int chars = 0;
        for (final Cue cue : cues) {
            final int length = cue.text.length();
            if (!current.isEmpty()
                    && (current.size() >= BATCH_CUES || chars + length > BATCH_CHARS)) {
                batches.add(current);
                current = new ArrayList<>();
                chars = 0;
            }
            current.add(cue);
            chars += length;
        }
        if (!current.isEmpty()) {
            batches.add(current);
        }
        return batches;
    }

    private static void translateBatch(@NonNull final List<Cue> batch) {
        try {
            final StringBuilder marked = new StringBuilder();
            for (int i = 0; i < batch.size(); i++) {
                marked.append("###").append(i).append("###\n")
                        .append(batch.get(i).text).append('\n');
            }
            final String translated = postTranslation(marked.toString());
            if (applyBatch(batch, translated)) {
                return;
            }
        } catch (final IOException e) {
            Log.w(TAG, "Batch translation failed, retrying cue by cue", e);
        }

        // A batch that cannot be split reliably is translated cue by cue instead, so a single
        // malformed marker never leaves a hole in the middle of the track.
        for (final Cue cue : batch) {
            try {
                cue.translated = postTranslation(cue.text).trim();
            } catch (final IOException e) {
                throw new IllegalStateException("Cue translation failed", e);
            }
        }
    }

    private static boolean applyBatch(@NonNull final List<Cue> batch,
                                      @NonNull final String translated) {
        final Matcher matcher = MARKER_PATTERN.matcher(translated);
        final List<Integer> indices = new ArrayList<>();
        final List<Integer> starts = new ArrayList<>();
        final List<Integer> ends = new ArrayList<>();
        while (matcher.find()) {
            indices.add(Integer.parseInt(matcher.group(1)));
            starts.add(matcher.end());
            ends.add(matcher.start());
        }
        if (indices.size() != batch.size()) {
            return false;
        }

        for (int i = 0; i < indices.size(); i++) {
            final int cueIndex = indices.get(i);
            if (cueIndex != i) {
                return false;
            }
            final int start = starts.get(i);
            final int end = i + 1 < ends.size() ? ends.get(i + 1) : translated.length();
            if (start > end) {
                return false;
            }
            batch.get(i).translated = translated.substring(start, end).trim();
        }
        return true;
    }

    @NonNull
    private static String postTranslation(@NonNull final String text) throws IOException {
        IOException lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return postTranslationOnce(text);
            } catch (final IOException e) {
                lastError = e;
                try {
                    Thread.sleep(1_200L);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted", interrupted);
                }
            }
        }
        throw lastError == null ? new IOException("Translation failed") : lastError;
    }

    @NonNull
    private static String postTranslationOnce(@NonNull final String text) throws IOException {
        final HttpURLConnection connection = openConnection(TRANSLATE_ENDPOINT, "POST");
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
                return parseTranslation(readStream(input));
            }
        } finally {
            connection.disconnect();
        }
    }

    @NonNull
    private static String parseTranslation(@NonNull final String json) throws IOException {
        try {
            final JSONArray root = new JSONArray(json);
            final JSONArray segments = root.optJSONArray(0);
            if (segments == null) {
                throw new IOException("Translation response without segments");
            }
            final StringBuilder out = new StringBuilder();
            for (int i = 0; i < segments.length(); i++) {
                final JSONArray segment = segments.optJSONArray(i);
                if (segment == null) {
                    continue;
                }
                final String piece = segment.optString(0, "");
                out.append(piece);
            }
            return out.toString();
        } catch (final JSONException e) {
            throw new IOException("Malformed translation response", e);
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

    @NonNull
    private static String buildTtml(@NonNull final List<Cue> cues) {
        final StringBuilder out = new StringBuilder(4_096);
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
                .append("<tt xmlns=\"http://www.w3.org/ns/ttml\" ")
                .append("xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" xml:lang=\"th\">\n")
                .append("<head><styling><style xml:id=\"s1\" tts:textAlign=\"center\"/>")
                .append("</styling></head>\n")
                .append("<body><div>\n");
        for (final Cue cue : cues) {
            out.append("<p begin=\"").append(cue.begin)
                    .append("\" end=\"").append(cue.end)
                    .append("\">").append(escape(cue.translated))
                    .append("</p>\n");
        }
        out.append("</div></body></tt>\n");
        return out.toString();
    }

    @NonNull
    private static String escape(@NonNull final String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\n", "<br/>");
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
                + "|" + (kind == null ? "" : kind);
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
    private static File cacheFile(@NonNull final Context context, @NonNull final String key) {
        final File dir = new File(context.getCacheDir(), CACHE_FOLDER);
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "Could not create Thai subtitle cache folder");
        }
        return new File(dir, key + ".ttml");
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

    private static final class Cue {
        private final String begin;
        private final String end;
        private final String text;
        private String translated;

        private Cue(@NonNull final String begin,
                    @NonNull final String end,
                    @NonNull final String text) {
            this.begin = begin;
            this.end = end;
            this.text = text;
            this.translated = text;
        }
    }
}
