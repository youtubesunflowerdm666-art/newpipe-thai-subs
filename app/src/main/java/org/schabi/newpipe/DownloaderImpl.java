package org.schabi.newpipe;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.error.ReCaptchaActivity;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult;
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper;
import org.schabi.newpipe.util.InfoCache;
import org.schabi.newpipe.util.potoken.PoTokenProviderImpl;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import okhttp3.CompressionInterceptor;
import okhttp3.Gzip;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import okhttp3.brotli.Brotli;

public final class DownloaderImpl extends Downloader {
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:153.0) Gecko/20100101 Firefox/153.0";
    public static final String YOUTUBE_RESTRICTED_MODE_COOKIE_KEY =
            "youtube_restricted_mode_key";
    public static final String YOUTUBE_RESTRICTED_MODE_COOKIE = "PREF=f2=8000000";
    public static final String YOUTUBE_DOMAIN = "youtube.com";
    private static final String YOUTUBEI_PLAYER_PATH = "/youtubei/v1/player";
    private static final String WEB_PLAYER_URL =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String GAPIS_PLAYER_URL =
            "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false";
    private static final String ANDROID_VR_CLIENT_VERSION = "1.65.10";
    private static final String ANDROID_VR_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 "
                    + "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";

    private static DownloaderImpl instance;
    private final Map<String, String> mCookies;
    private final OkHttpClient client;

    private DownloaderImpl(final OkHttpClient.Builder builder) {
        this.client = builder
                .readTimeout(30, TimeUnit.SECONDS)
//                .cache(new Cache(new File(context.getExternalCacheDir(), "okhttp"),
//                        16 * 1024 * 1024))
                .addInterceptor(new CompressionInterceptor(
                        Brotli.INSTANCE,
                        Gzip.INSTANCE))
                .build();
        this.mCookies = new HashMap<>();
    }

    @NonNull
    public OkHttpClient getClient() {
        return client;
    }

    /**
     * It's recommended to call exactly once in the entire lifetime of the application.
     *
     * @param builder if null, default builder will be used
     * @return a new instance of {@link DownloaderImpl}
     */
    public static DownloaderImpl init(@Nullable final OkHttpClient.Builder builder) {
        instance = new DownloaderImpl(
                builder != null ? builder : new OkHttpClient.Builder());
        return instance;
    }

    public static DownloaderImpl getInstance() {
        return instance;
    }

    public String getCookies(final String url) {
        final String youtubeCookie = url.contains(YOUTUBE_DOMAIN)
                ? getCookie(YOUTUBE_RESTRICTED_MODE_COOKIE_KEY) : null;

        // Recaptcha cookie is always added TODO: not sure if this is necessary
        return Stream.of(youtubeCookie, getCookie(ReCaptchaActivity.RECAPTCHA_COOKIES_KEY))
                .filter(Objects::nonNull)
                .flatMap(cookies -> Arrays.stream(cookies.split("; *")))
                .distinct()
                .collect(Collectors.joining("; "));
    }

    public String getCookie(final String key) {
        return mCookies.get(key);
    }

    public void setCookie(final String key, final String cookie) {
        mCookies.put(key, cookie);
    }

    public void removeCookie(final String key) {
        mCookies.remove(key);
    }

    public void updateYoutubeRestrictedModeCookies(final Context context) {
        final String restrictedModeEnabledKey =
                context.getString(R.string.youtube_restricted_mode_enabled);
        final boolean restrictedModeEnabled = PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(restrictedModeEnabledKey, false);
        updateYoutubeRestrictedModeCookies(restrictedModeEnabled);
    }

    public void updateYoutubeRestrictedModeCookies(final boolean youtubeRestrictedModeEnabled) {
        if (youtubeRestrictedModeEnabled) {
            setCookie(YOUTUBE_RESTRICTED_MODE_COOKIE_KEY,
                    YOUTUBE_RESTRICTED_MODE_COOKIE);
        } else {
            removeCookie(YOUTUBE_RESTRICTED_MODE_COOKIE_KEY);
        }
        InfoCache.getInstance().clearCache();
    }

    /**
     * Get the size of the content that the url is pointing by firing a HEAD request.
     *
     * @param url an url pointing to the content
     * @return the size of the content, in bytes
     */
    public long getContentLength(final String url) throws IOException {
        try {
            final Response response = head(url);
            return Long.parseLong(response.getHeader("Content-Length"));
        } catch (final NumberFormatException e) {
            throw new IOException("Invalid content length", e);
        } catch (final ReCaptchaException e) {
            throw new IOException(e);
        }
    }

    @Override
    public Response execute(@NonNull final Request request)
            throws IOException, ReCaptchaException {
        final String httpMethod = request.httpMethod();
        final String url = request.url();
        final Map<String, List<String>> headers = request.headers();
        final byte[] dataToSend = request.dataToSend();

        RequestBody requestBody = null;
        if (dataToSend != null) {
            requestBody = RequestBody.create(dataToSend);
        }

        final okhttp3.Request.Builder requestBuilder = new okhttp3.Request.Builder()
                .method(httpMethod, requestBody)
                .url(url)
                .addHeader("User-Agent", USER_AGENT);

        final String cookies = getCookies(url);
        if (!cookies.isEmpty()) {
            requestBuilder.addHeader("Cookie", cookies);
        }

        headers.forEach((headerName, headerValueList) -> {
            requestBuilder.removeHeader(headerName);
            headerValueList.forEach(headerValue ->
                    requestBuilder.addHeader(headerName, headerValue));
        });

        try (
                okhttp3.Response response = client.newCall(requestBuilder.build()).execute()
        ) {
            if (response.code() == 429) {
                throw new ReCaptchaException("reCaptcha Challenge requested", url);
            }

            String responseBodyToReturn = null;
            try (ResponseBody body = response.body()) {
                responseBodyToReturn = body.string();
            }

            if (response.code() == 200
                    && url.contains(YOUTUBEI_PLAYER_PATH)
                    && dataToSend != null) {
                responseBodyToReturn = retryBlockedYouTubePlayer(
                        url, headers, dataToSend, responseBodyToReturn);
            }

            final String latestUrl = response.request().url().toString();
            return new Response(
                    response.code(),
                    response.message(),
                    response.headers().toMultimap(),
                    responseBodyToReturn,
                    latestUrl);
        }
    }

    /**
     * NewPipeExtractor fetches the YouTube player only with the VISIONOS client, which YouTube
     * answers with a "Sign in to confirm you're not a bot" (or UNPLAYABLE) error on flagged IPs.
     * Retry the same player request with other clients before giving up.
     */
    private String retryBlockedYouTubePlayer(@NonNull final String url,
                                             @NonNull final Map<String, List<String>> headers,
                                             @NonNull final byte[] dataToSend,
                                             @NonNull final String originalBody) {
        try {
            final JSONObject responseRoot = new JSONObject(originalBody);
            if (!needsPlayerFallback(responseRoot)) {
                return originalBody;
            }

            final JSONObject requestRoot = new JSONObject(
                    new String(dataToSend, StandardCharsets.UTF_8));
            String videoId = requestRoot.optString("videoId", "");
            if (videoId.isEmpty()) {
                videoId = queryParam(url, "id");
            }
            if (videoId.isEmpty()) {
                final JSONObject videoDetails = responseRoot.optJSONObject("videoDetails");
                if (videoDetails != null) {
                    videoId = videoDetails.optString("videoId", "");
                }
            }
            if (videoId.isEmpty()) {
                return originalBody;
            }
            requestRoot.put("videoId", videoId);

            PoTokenResult poTokenResult = null;
            try {
                poTokenResult = PoTokenProviderImpl.INSTANCE.getWebClientPoToken(videoId);
            } catch (final Throwable ignored) {
                // no PoToken available, rely on the other fallbacks
            }

            String visitorData = getRequestVisitorData(requestRoot);
            if (visitorData.isEmpty() && poTokenResult != null
                    && poTokenResult.visitorData != null) {
                visitorData = poTokenResult.visitorData;
            }

            String fallbackBody = tryAndroidVrPlayer(requestRoot, visitorData);
            if (fallbackBody == null) {
                fallbackBody = tryWebPlayer(requestRoot, videoId, visitorData, poTokenResult);
            }
            if (fallbackBody == null) {
                fallbackBody = retryOriginalPlayer(url, headers, dataToSend);
            }
            return fallbackBody != null ? fallbackBody : originalBody;
        } catch (final Throwable ignored) {
            return originalBody;
        }
    }

    private static boolean needsPlayerFallback(@NonNull final JSONObject root) {
        final JSONObject playabilityStatus = root.optJSONObject("playabilityStatus");
        if (playabilityStatus == null) {
            return false;
        }
        final String status = playabilityStatus.optString("status", "");
        final String reason = playabilityStatus.optString("reason", "");
        if ("LOGIN_REQUIRED".equalsIgnoreCase(status)) {
            return reason.toLowerCase(Locale.ROOT).contains("bot");
        }
        return "UNPLAYABLE".equalsIgnoreCase(status) || "ERROR".equalsIgnoreCase(status);
    }

    private static boolean isUsableFallbackResponse(@NonNull final String responseBody) {
        try {
            final JSONObject root = new JSONObject(responseBody);
            final JSONObject playabilityStatus = root.optJSONObject("playabilityStatus");
            if (playabilityStatus == null
                    || !"OK".equalsIgnoreCase(playabilityStatus.optString("status", ""))) {
                return false;
            }
            final JSONObject videoDetails = root.optJSONObject("videoDetails");
            if (videoDetails == null || videoDetails.optString("videoId", "").isEmpty()) {
                return false;
            }
            final JSONObject streamingData = root.optJSONObject("streamingData");
            if (streamingData == null) {
                return false;
            }
            return hasPlayableFormats(streamingData.optJSONArray("formats"))
                    || hasPlayableFormats(streamingData.optJSONArray("adaptiveFormats"))
                    || !streamingData.optString("hlsManifestUrl", "").isEmpty();
        } catch (final Throwable ignored) {
            return false;
        }
    }

    private static boolean hasPlayableFormats(@Nullable final JSONArray formats) {
        if (formats == null) {
            return false;
        }
        for (int i = 0; i < formats.length(); i++) {
            final JSONObject format = formats.optJSONObject(i);
            if (format == null) {
                continue;
            }
            if (!format.optString("url", "").isEmpty()
                    || !format.optString("signatureCipher", "").isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static String getRequestVisitorData(@NonNull final JSONObject requestRoot) {
        final JSONObject context = requestRoot.optJSONObject("context");
        if (context == null) {
            return "";
        }
        final JSONObject client = context.optJSONObject("client");
        if (client == null) {
            return "";
        }
        return client.optString("visitorData", "");
    }

    private static String queryParam(@NonNull final String url, @NonNull final String name) {
        final int queryStart = url.indexOf('?');
        if (queryStart < 0) {
            return "";
        }
        for (final String pair : url.substring(queryStart + 1).split("&")) {
            final int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            if (name.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (final Exception ignored) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return "";
    }

    @Nullable
    private String tryAndroidVrPlayer(@NonNull final JSONObject requestRoot,
                                      @NonNull final String visitorData) {
        try {
            final JSONObject root = new JSONObject(requestRoot.toString());
            JSONObject context = root.optJSONObject("context");
            if (context == null) {
                context = new JSONObject();
                root.put("context", context);
            }
            final JSONObject originalClient = context.optJSONObject("client");
            final JSONObject client = new JSONObject();
            client.put("clientName", "ANDROID_VR");
            client.put("clientVersion", ANDROID_VR_CLIENT_VERSION);
            client.put("deviceMake", "Oculus");
            client.put("deviceModel", "Quest 3");
            client.put("osName", "Android");
            client.put("osVersion", "12L");
            client.put("androidSdkVersion", 32);
            client.put("userAgent", ANDROID_VR_USER_AGENT);
            copyClientField(originalClient, client, "hl");
            copyClientField(originalClient, client, "gl");
            copyClientField(originalClient, client, "utcOffsetMinutes");
            if (!visitorData.isEmpty()) {
                client.put("visitorData", visitorData);
            }
            context.put("client", client);

            final Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", ANDROID_VR_USER_AGENT);
            headers.put("X-YouTube-Client-Name", "28");
            headers.put("X-YouTube-Client-Version", ANDROID_VR_CLIENT_VERSION);
            headers.put("X-Goog-Api-Format-Version", "2");
            if (!visitorData.isEmpty()) {
                headers.put("X-Goog-Visitor-Id", visitorData);
            }

            final String body = root.toString();
            String responseBody = executePlayerJsonPost(WEB_PLAYER_URL, headers, body);
            if (responseBody != null && isUsableFallbackResponse(responseBody)) {
                return responseBody;
            }
            responseBody = executePlayerJsonPost(GAPIS_PLAYER_URL, headers, body);
            if (responseBody != null && isUsableFallbackResponse(responseBody)) {
                return responseBody;
            }
        } catch (final Throwable ignored) {
            // try the next fallback
        }
        return null;
    }

    @Nullable
    private String tryWebPlayer(@NonNull final JSONObject requestRoot,
                                @NonNull final String videoId,
                                @NonNull final String visitorData,
                                @Nullable final PoTokenResult poTokenResult) {
        try {
            if (poTokenResult == null || poTokenResult.playerRequestPoToken == null) {
                return null;
            }

            final JSONObject originalContext = requestRoot.optJSONObject("context");
            final JSONObject originalClient = originalContext == null
                    ? null : originalContext.optJSONObject("client");
            final String clientVersion = YoutubeParsingHelper.getClientVersion();

            final JSONObject client = new JSONObject();
            client.put("clientName", "WEB");
            client.put("clientVersion", clientVersion);
            client.put("clientScreen", "WATCH");
            copyClientField(originalClient, client, "hl");
            copyClientField(originalClient, client, "gl");
            copyClientField(originalClient, client, "utcOffsetMinutes");
            final String webVisitorData = poTokenResult.visitorData != null
                    ? poTokenResult.visitorData : visitorData;
            if (!webVisitorData.isEmpty()) {
                client.put("visitorData", webVisitorData);
            }
            final JSONObject context = new JSONObject();
            context.put("client", client);
            context.put("user", new JSONObject().put("lockedSafetyMode", false));
            context.put("request", new JSONObject().put("useSsl", true));

            final JSONObject body = new JSONObject();
            body.put("context", context);
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            if (requestRoot.has("cpn")) {
                body.put("cpn", requestRoot.optString("cpn"));
            }
            body.put("serviceIntegrityDimensions",
                    new JSONObject().put("poToken", poTokenResult.playerRequestPoToken));

            final Map<String, List<String>> youtubeHeaders =
                    new HashMap<>(YoutubeParsingHelper.getYouTubeHeaders());
            final Map<String, String> headers = new HashMap<>();
            for (final Map.Entry<String, List<String>> header : youtubeHeaders.entrySet()) {
                if (!header.getValue().isEmpty()) {
                    headers.put(header.getKey(), header.getValue().get(0));
                }
            }
            headers.put("User-Agent", USER_AGENT);
            headers.put("X-YouTube-Client-Name", "1");
            headers.put("X-YouTube-Client-Version", clientVersion);
            if (!webVisitorData.isEmpty()) {
                headers.put("X-Goog-Visitor-Id", webVisitorData);
            }

            final String responseBody = executePlayerJsonPost(
                    WEB_PLAYER_URL, headers, body.toString());
            if (responseBody != null && isUsableFallbackResponse(responseBody)) {
                return appendPotToStreamingData(responseBody, poTokenResult.streamingDataPoToken);
            }
        } catch (final Throwable ignored) {
            // no usable fallback
        }
        return null;
    }

    @NonNull
    private static String appendPotToStreamingData(@NonNull final String responseBody,
                                                   @Nullable final String streamingPot) {
        if (streamingPot == null || streamingPot.isEmpty()) {
            return responseBody;
        }
        try {
            final JSONObject root = new JSONObject(responseBody);
            final JSONObject streamingData = root.optJSONObject("streamingData");
            if (streamingData == null) {
                return responseBody;
            }
            appendPotToFormats(streamingData.optJSONArray("formats"), streamingPot);
            appendPotToFormats(streamingData.optJSONArray("adaptiveFormats"), streamingPot);
            return root.toString();
        } catch (final Throwable ignored) {
            return responseBody;
        }
    }

    private static void appendPotToFormats(@Nullable final JSONArray formats,
                                           @NonNull final String pot) throws Exception {
        if (formats == null) {
            return;
        }
        for (int i = 0; i < formats.length(); i++) {
            final JSONObject format = formats.optJSONObject(i);
            if (format == null) {
                continue;
            }
            final String formatUrl = format.optString("url", "");
            if (!formatUrl.isEmpty()) {
                format.put("url", appendPotParam(formatUrl, pot));
            }
            final String cipher = format.optString("signatureCipher", "");
            if (!cipher.isEmpty()) {
                format.put("signatureCipher", appendPotToSignatureCipher(cipher, pot));
            }
        }
    }

    private static String appendPotToSignatureCipher(@NonNull final String cipher,
                                                     @NonNull final String pot) {
        try {
            final Map<String, String> params = new LinkedHashMap<>();
            for (final String pair : cipher.split("&")) {
                final int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                final String key = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                final String value = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                params.put(key, value);
            }
            final String cipherUrl = params.get("url");
            if (cipherUrl == null) {
                return cipher;
            }
            params.put("url", appendPotParam(cipherUrl, pot));
            final StringBuilder sb = new StringBuilder();
            for (final Map.Entry<String, String> entry : params.entrySet()) {
                if (sb.length() > 0) {
                    sb.append('&');
                }
                sb.append(URLEncoder.encode(entry.getKey(), "UTF-8"))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), "UTF-8"));
            }
            return sb.toString();
        } catch (final Throwable ignored) {
            return cipher;
        }
    }

    private static String appendPotParam(@NonNull final String url, @NonNull final String pot) {
        try {
            return url + (url.contains("?") ? "&" : "?") + "pot="
                    + URLEncoder.encode(pot, "UTF-8");
        } catch (final Throwable ignored) {
            return url;
        }
    }

    @Nullable
    private String retryOriginalPlayer(@NonNull final String url,
                                       @NonNull final Map<String, List<String>> requestHeaders,
                                       @NonNull final byte[] dataToSend) {
        try {
            Thread.sleep(1500);
            final Map<String, String> headers = new HashMap<>();
            for (final Map.Entry<String, List<String>> header : requestHeaders.entrySet()) {
                if (header.getValue() != null && !header.getValue().isEmpty()) {
                    headers.put(header.getKey(), header.getValue().get(0));
                }
            }
            headers.put("Content-Type", "application/json");
            final String responseBody = executePlayerJsonPost(
                    url, headers, new String(dataToSend, StandardCharsets.UTF_8));
            if (responseBody != null && isUsableFallbackResponse(responseBody)) {
                return responseBody;
            }
        } catch (final Throwable ignored) {
            // give up
        }
        return null;
    }

    private static void copyClientField(@Nullable final JSONObject source,
                                        @NonNull final JSONObject target,
                                        @NonNull final String key) throws Exception {
        if (source != null && source.has(key) && !source.isNull(key)) {
            target.put(key, source.opt(key));
        }
    }

    @Nullable
    private String executePlayerJsonPost(@NonNull final String url,
                                         @NonNull final Map<String, String> headers,
                                         @NonNull final String jsonBody) throws IOException {
        final okhttp3.Request.Builder requestBuilder = new okhttp3.Request.Builder()
                .url(url)
                .post(RequestBody.create(jsonBody.getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json");
        for (final Map.Entry<String, String> header : headers.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        final String cookies = getCookies(url);
        if (!cookies.isEmpty()) {
            requestBuilder.addHeader("Cookie", cookies);
        }
        try (okhttp3.Response response = client.newCall(requestBuilder.build()).execute()) {
            if (response.code() != 200 || response.body() == null) {
                return null;
            }
            return response.body().string();
        }
    }
}
