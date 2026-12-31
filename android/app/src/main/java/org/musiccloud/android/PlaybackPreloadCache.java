package org.musiccloud.android;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheKeyFactory;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Media3 SimpleCache + CacheWriter next-track audio preloader (P1-01).
 * Reuses the exact cached byte prefix [0..N-1] when ExoPlayer plays the next track,
 * truly aborts in-flight downloads on cancelPreload(), enforces strict per-quality byte caps,
 * enforces confirmed Wi-Fi in wifi_only mode, isolates keys by account ID, and never logs token URLs.
 */
@OptIn(markerClass = UnstableApi.class)
final class PlaybackPreloadCache implements AutoCloseable {
    static final String MODE_OFF = "off";
    static final String MODE_SMART = "smart";
    static final String MODE_WIFI_ONLY = "wifi_only";

    private static final long MAX_DISK_CACHE_BYTES = 24L * 1024L * 1024L;

    private Context context;
    private SongDownloadStore downloads;
    interface SourceListener { void opened(long owner, Uri uri, String localQuality); }
    SourceListener sourceListener = (owner, uri, quality) -> { };
    private final Cache cache;
    private final boolean ownsCache;
    private final DataSource.Factory upstreamFactory;
    private final CacheKeyFactory keyFactory;
    private final CacheDataSource.Factory playbackFactory;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MusicCloudPreload");
        t.setDaemon(true);
        return t;
    });

    private final AtomicLong accountId = new AtomicLong(0L);
    private final AtomicLong taskGeneration = new AtomicLong(0L);
    private volatile long activeTaskId = 0L;
    private volatile String activeKey = "";
    private volatile String completedKey = "";
    private volatile AtomicBoolean activeCancel = new AtomicBoolean(false);
    private volatile CacheWriter activeWriter;
    private volatile boolean closed;

    PlaybackPreloadCache(Context context, DataSource.Factory upstream) {
        this(createDiskCache(context), true, upstream);
        this.context = context.getApplicationContext();
        downloads = SongDownloadStore.get(context);
    }

    PlaybackPreloadCache(Cache cache, boolean ownsCache, DataSource.Factory upstream) {
        this.cache = cache;
        this.ownsCache = ownsCache;
        this.upstreamFactory = upstream;
        this.keyFactory = spec -> cacheKey(accountId.get(), spec.uri);
        this.playbackFactory = new CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory(keyFactory)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    private static Cache createDiskCache(Context context) {
        File dir = new File(context.getCacheDir(), "playback_preload_cache");
        return new SimpleCache(dir, new LeastRecentlyUsedCacheEvictor(MAX_DISK_CACHE_BYTES),
                new StandaloneDatabaseProvider(context.getApplicationContext()));
    }

    DataSource.Factory mediaDataSourceFactory() { return downloads == null ? playbackFactory :
            () -> new DownloadDataSource(context, downloads, accountId, playbackFactory, sourceListener); }

    void setAccountId(long uid) {
        long previous = accountId.getAndSet(Math.max(0L, uid));
        if (previous != uid) {
            cancelPreload();
            completedKey = "";
        }
    }

    static String cacheKey(long uid, Uri uri) {
        if (uri == null) return uid + ":unknown";
        String path = uri.getPath() == null ? "" : uri.getPath();
        String quality = uri.getQueryParameter("quality");
        if (quality == null || quality.isEmpty()) quality = "original";
        return uid + ":" + path + ":" + quality;
    }

    static long maxBytesForQuality(String quality) {
        return switch (AdaptiveQualityController.normalize(quality)) {
            case "standard" -> 512L * 1024L;
            case "high" -> 1024L * 1024L;
            case "hires" -> 2560L * 1024L;
            default -> 1536L * 1024L; // original / lossless: ~6-10s prefix, never full lossless download
        };
    }

    /**
     * Strict preload eligibility check: in MODE_WIFI_ONLY, unknown/unconfirmed networks are NEVER
     * allowed to preload by default; confirmed unmetered Wi-Fi/Ethernet is required.
     */
    static boolean shouldAllowPreload(String mode, boolean metered, boolean confirmedUnmeteredWifi) {
        if (MODE_OFF.equals(mode)) return false;
        if (MODE_WIFI_ONLY.equals(mode)) return confirmedUnmeteredWifi && !metered;
        return true;
    }

    static boolean shouldAllowPreload(String mode, boolean metered) {
        return shouldAllowPreload(mode, metered, false);
    }

    long cachedBytes(String songId, String quality) {
        if (closed || songId == null || songId.isEmpty()) return 0L;
        String key = cacheKey(accountId.get(), PlaybackTransport.streamUri(songId, quality));
        return cache.getCachedBytes(key, 0L, maxBytesForQuality(quality));
    }

    boolean isPreloaded(String songId, String quality) {
        if (closed || songId == null || songId.isEmpty()) return false;
        long maxBytes = maxBytesForQuality(quality);
        String key = cacheKey(accountId.get(), PlaybackTransport.streamUri(songId, quality));
        long cached = cache.getCachedBytes(key, 0L, maxBytes);
        if (cached <= 0L) return false;
        long minUsable = Math.min(256L * 1024L, maxBytes);
        return cached >= minUsable || key.equals(completedKey);
    }

    /** Preloads a bounded head prefix of the authoritative next track into SimpleCache. */
    void preloadNext(String songId, String quality) {
        if (closed || songId == null || songId.isEmpty() || accountId.get() <= 0L) return;
        Uri uri = PlaybackTransport.streamUri(songId, quality);
        String key = cacheKey(accountId.get(), uri);
        long maxBytes = maxBytesForQuality(quality);
        long minUsable = Math.min(256L * 1024L, maxBytes);
        // 1. In-flight deduplication ONLY: NEVER set completedKey while download is still running!
        if (key.equals(activeKey)) {
            return;
        }
        // 2. Already fully cached on disk:
        long existingBytes = cache.getCachedBytes(key, 0L, maxBytes);
        if (existingBytes >= maxBytes) {
            completedKey = key;
            return;
        }
        // 3. Previously completed short/usable stream still present in cache:
        if (key.equals(completedKey)) {
            if (existingBytes >= minUsable || existingBytes > 0L) {
                return;
            }
            completedKey = "";
        }
        cancelPreload();
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        final long expectedUid = accountId.get();
        final long taskId = taskGeneration.incrementAndGet();
        activeCancel = cancelFlag;
        activeTaskId = taskId;
        activeKey = key;

        worker.execute(() -> {
            BooleanSupplier isCancelled = () -> closed || cancelFlag.get()
                    || accountId.get() != expectedUid || activeTaskId != taskId;
            if (isCancelled.getAsBoolean()) return;
            if (downloads != null) {
                try {
                    // Keep activeKey until a different track is requested or preload is cancelled.
                    if (downloads.best(expectedUid, Long.parseLong(songId)) != null) return;
                } catch (RuntimeException unavailable) { /* Continue with normal preload. */ }
            }
            DataSpec spec = new DataSpec.Builder()
                    .setUri(uri)
                    .setPosition(0L)
                    .setLength(maxBytes)
                    .setKey(key)
                    .build();
            DataSource.Factory guardedUpstream = () -> new CancellableDataSource(upstreamFactory.createDataSource(), isCancelled);
            CacheDataSource dataSource = new CacheDataSource.Factory()
                    .setCache(cache)
                    .setCacheKeyFactory(keyFactory)
                    .setUpstreamDataSourceFactory(guardedUpstream)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .createDataSource();
            final CacheWriter[] holder = new CacheWriter[1];
            CacheWriter writer = new CacheWriter(dataSource, spec, null, (reqLen, bytesCached, newBytes) -> {
                if (isCancelled.getAsBoolean() && holder[0] != null) {
                    holder[0].cancel();
                }
            });
            holder[0] = writer;
            activeWriter = writer;
            // Close the race window if cancelPreload() ran right before activeWriter was assigned.
            if (isCancelled.getAsBoolean()) {
                writer.cancel();
                return;
            }
            try {
                writer.cache();
                if (!isCancelled.getAsBoolean() && cache.getCachedBytes(key, 0L, maxBytes) > 0L) {
                    completedKey = key;
                }
            } catch (IOException | RuntimeException ignored) {
                // Preload cancellations and failures are silent and never surface error dialogs.
            } finally {
                if (activeTaskId == taskId) {
                    if (activeKey.equals(key)) activeKey = "";
                    if (activeWriter == writer) activeWriter = null;
                }
            }
        });
    }

    void cancelPreload() {
        activeTaskId = taskGeneration.incrementAndGet();
        activeCancel.set(true);
        activeKey = "";
        CacheWriter writer = activeWriter;
        activeWriter = null;
        if (writer != null) {
            writer.cancel();
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        cancelPreload();
        worker.shutdownNow();
        if (ownsCache) {
            try { cache.release(); }
            catch (RuntimeException ignored) { }
        }
    }

    /** Decorator that immediately throws InterruptedIOException on open/read once cancelled. */
    private static final class CancellableDataSource implements DataSource {
        private final DataSource delegate;
        private final BooleanSupplier cancelled;

        CancellableDataSource(DataSource delegate, BooleanSupplier cancelled) {
            this.delegate = delegate;
            this.cancelled = cancelled;
        }

        private void checkCancelled() throws InterruptedIOException {
            if (cancelled.getAsBoolean()) {
                throw new InterruptedIOException("Preload cancelled");
            }
        }

        @Override public void addTransferListener(TransferListener transferListener) {
            delegate.addTransferListener(transferListener);
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            checkCancelled();
            return delegate.open(dataSpec);
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            checkCancelled();
            int n = delegate.read(buffer, offset, length);
            if (n == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT;
            return n;
        }

        @Override public Uri getUri() { return delegate.getUri(); }

        @Override public Map<String, List<String>> getResponseHeaders() { return delegate.getResponseHeaders(); }

        @Override public void close() throws IOException { delegate.close(); }
    }
}
