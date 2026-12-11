package com.android.fmradio;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Optional, asynchronous cover lookup for live RDS song metadata. */
final class FmArtworkProvider {
    private static final String TAG = "FmArtworkProvider";
    private static final String USER_AGENT =
            "FMRadio.vendor/2.0 (https://github.com/universal7880/android_packages_apps_FMRadio.vendor)";
    private static final String PREFS = "album_artwork";
    private static final String ENABLED = "opt_in_enabled";
    private static final long CACHE_LIMIT = 10L * 1024 * 1024;
    private static final int DOWNLOAD_LIMIT = 2 * 1024 * 1024;
    private static final long RETRY_MS = 5 * 60 * 1000L;
    private static final long LOOKUP_INTERVAL_MS = 3000L;
    private static final long TRANSIENT_RETRY_MS = 60_000L;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_RELEASES = 8;

    private static final Object REQUEST_LOCK = new Object();
    private static long sNextRequestAt;

    private final Context mContext;
    private final Runnable mCallback;
    private final File mCacheDir;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor mWorker = new ScheduledThreadPoolExecutor(1);
    // Only the worker thread accesses this cache and the rate limiter.
    private final LruCache<String, Long> mFailures = new LruCache<>(64);
    private long mGeneration;
    private String mKey;
    private Bitmap mArtwork;
    private Future<?> mTask;
    private long mRetryAt;
    private boolean mClosed;

    FmArtworkProvider(Context context, Runnable callback) {
        mContext = context.getApplicationContext();
        mCallback = callback;
        mCacheDir = new File(mContext.getCacheDir(), "album_artwork");
        mWorker.setRemoveOnCancelPolicy(true);
    }

    static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(ENABLED, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(ENABLED, enabled).apply();
    }

    synchronized Bitmap getArtwork(int station, String radioText, boolean playing) {
        if (mClosed || !isEnabled(mContext)) {
            reset();
            return null;
        }
        String[] track = parseTrack(radioText);
        if (track == null) {
            reset();
            return null;
        }
        String trackKey = normalize(track[0]) + "\n" + normalize(track[1]);
        String key = station + ":" + trackKey;
        if (!key.equals(mKey)) {
            reset();
            mKey = key;
        }
        if (!playing) {
            if (mTask != null) {
                mTask.cancel(true);
                mTask = null;
                mGeneration++;
            }
            return mArtwork;
        }
        if (mArtwork == null && mTask == null && SystemClock.elapsedRealtime() >= mRetryAt) {
            long generation = mGeneration;
            mTask = mWorker.schedule(() -> load(track, trackKey, generation),
                    1500, TimeUnit.MILLISECONDS);
        }
        return mArtwork;
    }

    synchronized void reset() {
        mGeneration++;
        if (mTask != null) {
            mTask.cancel(true);
            mTask = null;
        }
        mKey = null;
        mArtwork = null;
        mRetryAt = 0;
    }

    synchronized void close() {
        mClosed = true;
        reset();
        mMain.removeCallbacksAndMessages(null);
        mWorker.shutdownNow();
    }

    private synchronized boolean isCurrent(long generation) {
        return !mClosed && generation == mGeneration && isEnabled(mContext);
    }

    private void checkCurrent(long generation) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || !isCurrent(generation)) {
            throw new InterruptedException();
        }
    }

    private void load(String[] track, String trackKey, long generation) {
        Bitmap result = null;
        long retryAt = SystemClock.elapsedRealtime() + RETRY_MS;
        try {
            checkCurrent(generation);
            File cached = new File(mCacheDir, digest(trackKey) + ".img");
            result = readCache(cached);
            if (result == null) {
                Long failedUntil = mFailures.get(trackKey);
                if (failedUntil != null && failedUntil > SystemClock.elapsedRealtime()) {
                    retryAt = failedUntil;
                } else {
                    checkCurrent(generation);
                    byte[] bytes = lookup(track, generation);
                    if (bytes != null) {
                        result = decode(bytes);
                        checkCurrent(generation);
                        if (result != null) writeCache(cached, bytes);
                    }
                    if (result == null) {
                        retryAt = SystemClock.elapsedRealtime() + RETRY_MS;
                        mFailures.put(trackKey, retryAt);
                    }
                }
            }
            checkCurrent(generation);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception e) {
            // Never log track metadata or search URLs.
            Log.d(TAG, "Artwork lookup failed: "
                    + (e instanceof HttpFailure
                            ? "HTTP " + ((HttpFailure) e).status
                            : e.getClass().getSimpleName()));

            retryAt = SystemClock.elapsedRealtime()
                    + TRANSIENT_RETRY_MS;

            synchronized (REQUEST_LOCK) {
                retryAt = Math.max(retryAt, sNextRequestAt);
            }

            mFailures.put(trackKey, retryAt);
        }
        synchronized (this) {
            if (!isCurrent(generation)) return;
            mTask = null;
            mArtwork = result;
            mRetryAt = retryAt;
        }
        if (result != null) {
            mMain.post(() -> {
                if (isCurrent(generation)) mCallback.run();
            });
        }
    }

    private static String[] parseTrack(String radioText) {
        if (radioText == null) return null;
        String text = radioText.trim();
        if (text.length() > 128 || text.endsWith("...") || text.endsWith("…")) return null;
        String[] parts = text.split("\\s+-\\s+|\\s*[–—]\\s*", 2);
        if (parts.length != 2) return null;
        parts[0] = parts[0].trim();
        parts[1] = parts[1].trim();
        if (normalize(parts[0]).isEmpty() || normalize(parts[1]).isEmpty()) return null;
        return parts;
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private byte[] lookup(String[] track, long generation) throws Exception {
        // Broadcasters may send either Artist - Title or Title - Artist.
        String query = "(artist:" + quote(track[0]) + " AND recording:" + quote(track[1])
                + ") OR (artist:" + quote(track[1]) + " AND recording:" + quote(track[0]) + ")";
        String url = "https://musicbrainz.org/ws/2/recording?fmt=json&limit=8&query="
                + URLEncoder.encode(query, "UTF-8");
        byte[] data = download(url, generation);
        if (data == null) return null;
        JSONArray recordings = new JSONObject(new String(data, StandardCharsets.UTF_8))
                .optJSONArray("recordings");
        if (recordings == null) return null;
        Map<String, ReleaseCandidate> releases = new LinkedHashMap<>();

        for (int i = 0; i < recordings.length(); i++) {
            JSONObject recording = recordings.optJSONObject(i);

            if (recording == null
                    || recording.optInt("score", 0) < 80) {
                continue;
            }

            if (!matches(recording, track[0], track[1])
                    && !matches(recording, track[1], track[0])) {
                continue;
            }

            JSONArray list = recording.optJSONArray("releases");
            if (list == null) continue;

            for (int j = 0; j < list.length(); j++) {
                JSONObject release = list.optJSONObject(j);

                if (release == null || !"Official".equalsIgnoreCase(
                        release.optString("status", "Official"))) {
                    continue;
                }

                try {
                    String id = UUID.fromString(
                            release.optString("id")).toString();

                    releases.putIfAbsent(id,
                            new ReleaseCandidate(id, release));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        List<ReleaseCandidate> candidates =
                new ArrayList<>(releases.values());

        candidates.sort(Comparator
                .comparingInt((ReleaseCandidate r) -> r.priority)
                .thenComparing(r -> r.date));

        int attempts = 0;

        for (ReleaseCandidate candidate : candidates) {
            if (attempts++ >= MAX_RELEASES) break;

            checkCurrent(generation);

            byte[] image = download(
                    "https://coverartarchive.org/release/"
                            + candidate.id + "/front-500",
                    generation);

            if (image != null && decode(image) != null) {
                return image;
            }
        }

        return null;
    }

    private static final class ReleaseCandidate {
        final String id;
        final String date;
        final int priority;

        ReleaseCandidate(String id, JSONObject release) {
            this.id = id;

            String releaseDate = release.optString("date", "");
            date = releaseDate.isEmpty() ? "9999" : releaseDate;

            JSONObject group = release.optJSONObject("release-group");

            String primary = group == null ? ""
                    : group.optString("primary-type");

            JSONArray secondary = group == null ? null
                    : group.optJSONArray("secondary-types");

            boolean compilation = false;
            boolean live = false;
            boolean otherSecondary = false;

            if (secondary != null) {
                for (int i = 0; i < secondary.length(); i++) {
                    String type = secondary.optString(i);

                    if ("Compilation".equalsIgnoreCase(type)) {
                        compilation = true;
                    } else if ("Live".equalsIgnoreCase(type)) {
                        live = true;
                    } else {
                        otherSecondary = true;
                    }
                }
            }

            if (live) {
                priority = 4;
            } else if (compilation) {
                priority = 3;
            } else if ("Album".equalsIgnoreCase(primary)
                    && !otherSecondary) {
                priority = 0;
            } else if ("EP".equalsIgnoreCase(primary)
                    || "Single".equalsIgnoreCase(primary)) {
                priority = 1;
            } else {
                priority = 2;
            }
        }
    }

    private static boolean matches(JSONObject recording, String artist, String title) {
        if (!normalize(recording.optString("title")).equals(normalize(title))) return false;
        JSONArray credits = recording.optJSONArray("artist-credit");
        if (credits == null) return false;
        StringBuilder full = new StringBuilder();
        String wanted = normalize(artist);
        boolean singleMatch = false;
        for (int i = 0; i < credits.length(); i++) {
            JSONObject credit = credits.optJSONObject(i);
            if (credit == null) continue;
            JSONObject entity = credit.optJSONObject("artist");
            String name = credit.optString("name");
            if (name.isEmpty() && entity != null) name = entity.optString("name");
            full.append(name).append(credit.optString("joinphrase", " "));
            if (wanted.equals(normalize(name)) || (entity != null
                    && wanted.equals(normalize(entity.optString("name"))))) singleMatch = true;
        }
        // Accept one exact credited artist when the broadcaster omits collaborators.
        return singleMatch || wanted.equals(normalize(full.toString()));
    }

    private static boolean trustedHost(String host) {
        host = host.toLowerCase(Locale.ROOT);
        return host.equals("musicbrainz.org") || host.equals("coverartarchive.org")
                || host.equals("archive.org") || host.endsWith(".archive.org");
    }

    private static final class HttpFailure extends IOException {
        final int status;
        final long retryAfter;

        HttpFailure(int status, long retryAfter) {
            super("HTTP " + status);
            this.status = status;
            this.retryAfter = retryAfter;
        }
    }

    private static long parseRetryAfter(String value) {
        if (value == null) return 0;

        try {
            return Math.max(0L, Math.multiplyExact(
                    Long.parseLong(value.trim()), 1000L));
        } catch (RuntimeException ignored) {
        }

        try {
            return Math.max(0L,
                    ZonedDateTime.parse(value,
                            DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant().toEpochMilli()
                            - System.currentTimeMillis());
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static void deferRequests(long delay) {
        synchronized (REQUEST_LOCK) {
            long now = SystemClock.elapsedRealtime();
            long deadline = now + Math.min(delay, Long.MAX_VALUE - now);
            sNextRequestAt = Math.max(sNextRequestAt, deadline);
        }
    }

    private void awaitRequestSlot(long generation) throws Exception {
        while (true) {
            checkCurrent(generation);

            long wait;

            synchronized (REQUEST_LOCK) {
                long now = SystemClock.elapsedRealtime();
                wait = sNextRequestAt - now;

                if (wait <= 0) {
                    sNextRequestAt = now + LOOKUP_INTERVAL_MS;
                    return;
                }
            }

            // Do not occupy the worker during long server cooldowns.
            if (wait > 30_000L) {
                throw new IOException("Artwork service cooldown");
            }

            Thread.sleep(wait);
        }
    }

    private static boolean isRetryable(int status) {
        return status == 429 || status == 500
                || status == 502 || status == 503
                || status == 504;
    }

    private byte[] download(String address, long generation)
            throws Exception {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            checkCurrent(generation);

            try {
                return downloadOnce(address, generation);
            } catch (HttpFailure e) {
                if (!isRetryable(e.status)) throw e;

                long backoff = attempt == 0
                        ? ThreadLocalRandom.current().nextLong(5000, 8001)
                        : ThreadLocalRandom.current().nextLong(15000, 20001);

                long delay = Math.max(backoff, e.retryAfter);

                boolean exhausted = attempt + 1 >= MAX_ATTEMPTS;

                if (exhausted) {
                    delay = Math.max(delay, TRANSIENT_RETRY_MS);
                }

                deferRequests(delay);

                if (exhausted || delay > 30_000L) {
                    throw e;
                }

                Log.d(TAG, "Temporary HTTP " + e.status
                        + ", retrying artwork request in "
                        + delay + " ms");
            }
        }

        return null;
    }

    private byte[] downloadOnce(String address, long generation)
            throws Exception {
        URL url = new URL(address);
        for (int redirects = 0; redirects <= 4; redirects++) {
            checkCurrent(generation);
            if (!"https".equals(url.getProtocol()) || !trustedHost(url.getHost())
                    || url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)) {
                throw new IOException("Untrusted URL");
            }
            awaitRequestSlot(generation);
            checkCurrent(generation);

            HttpURLConnection connection =
                    (HttpURLConnection) url.openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(6000);
                connection.setReadTimeout(6000);
                connection.setRequestProperty("User-Agent", USER_AGENT);
                int code = connection.getResponseCode();
                if (code == 404) return null;
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new IOException("Missing redirect");
                    url = new URL(url, location);
                    // Some Archive redirects use HTTP; require HTTPS instead.
                    if ("http".equals(url.getProtocol()) && trustedHost(url.getHost())) {
                        url = new URL("https", url.getHost(), url.getFile());
                    }
                    continue;
                }
                if (code != 200) {
                    throw new HttpFailure(code,
                            parseRetryAfter(
                                    connection.getHeaderField("Retry-After")));
                }
                if (connection.getContentLengthLong() > DOWNLOAD_LIMIT) throw new IOException("Response too large");
                try (InputStream in = connection.getInputStream();
                        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        checkCurrent(generation);
                        if (out.size() + count > DOWNLOAD_LIMIT) throw new IOException("Response too large");
                        out.write(buffer, 0, count);
                    }
                    return out.toByteArray();
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0
                || options.outWidth > 8192 || options.outHeight > 8192) return null;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 500) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    private Bitmap readCache(File file) {
        if (!file.isFile() || file.length() > DOWNLOAD_LIMIT) return null;
        try (InputStream in = new java.io.FileInputStream(file);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > DOWNLOAD_LIMIT) return null;
                out.write(buffer, 0, count);
            }
            Bitmap bitmap = decode(out.toByteArray());
            if (bitmap != null) file.setLastModified(System.currentTimeMillis());
            else file.delete();
            return bitmap;
        } catch (IOException e) {
            return null;
        }
    }

    private void writeCache(File file, byte[] data) {
        if (!mCacheDir.isDirectory() && !mCacheDir.mkdirs()) return;
        File tmp = new File(mCacheDir, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        } catch (IOException e) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) tmp.delete();
        File[] files = mCacheDir.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        long total = 0;
        for (File f : files) total += f.length();
        for (File f : files) {
            if (total <= CACHE_LIMIT) break;
            long size = f.length();
            if (f.delete()) total -= size;
        }
    }

    private static String digest(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return hex.toString();
    }
}
