package org.musiccloud.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.LruCache;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.BitmapLoader;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.BitmapUtil;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Keeps playback artwork available to both the platform session and its media notification. */
@OptIn(markerClass = UnstableApi.class)
final class PlaybackArtwork implements BitmapLoader, AutoCloseable {
    private static final int RADIUS = 3;
    private static final int THUMBNAIL_SIZE = 512;
    private static final int MEMORY_BYTES = 8 * 1024 * 1024;
    private static final long DISK_BYTES = 16L * 1024 * 1024;

    private final File directory;
    private final Object diskLock = new Object();
    private final PlaybackTransport transport;
    private final ScheduledThreadPoolExecutor workers = new ScheduledThreadPoolExecutor(2);
    private final ListeningExecutorService decoder = MoreExecutors.listeningDecorator(workers);
    private final LruCache<Uri, Bitmap> memory = new LruCache<>(MEMORY_BYTES) {
        @Override protected int sizeOf(Uri key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final Map<Uri, CoverRequest> pending = new HashMap<>();
    private final Set<Uri> unavailable = new HashSet<>();
    private Set<Uri> window = Collections.emptySet();
    private Uri current;
    private boolean canPrefetch;
    private boolean closed;
    private int coverCacheGeneration;

    PlaybackArtwork(File cacheDir, PlaybackTransport transport) {
        this.directory = new File(cacheDir, "media-artwork-v1");
        this.transport = transport;
        workers.setRemoveOnCancelPolicy(true);
    }

    @Override public boolean supportsMimeType(String mimeType) { return Util.isBitmapFactorySupportedMimeType(mimeType); }

    @Override public synchronized ListenableFuture<Bitmap> decodeBitmap(byte[] data) {
        if (closed) return Futures.immediateCancelledFuture();
        return decoder.submit(() -> decode(data));
    }

    @Override public ListenableFuture<Bitmap> loadBitmapFromMetadata(MediaMetadata metadata) {
        if (!PlaybackTransport.isArtworkUri(metadata.artworkUri)) {
            // A completed result also retires callbacks from the previous song when this one has no cover.
            return metadata.artworkData == null ? Futures.immediateFuture(null) : decodeBitmap(metadata.artworkData);
        }
        ListenableFuture<Bitmap> cover = loadBitmap(metadata.artworkUri);
        return metadata.artworkData == null ? cover : Futures.catchingAsync(cover, IOException.class,
                error -> decodeBitmap(metadata.artworkData), MoreExecutors.directExecutor());
    }

    @Override public synchronized ListenableFuture<Bitmap> loadBitmap(Uri uri) {
        if (closed) return Futures.immediateCancelledFuture();
        refreshUnavailable();
        if (!PlaybackTransport.isArtworkUri(uri) || unavailable.contains(uri)) {
            return Futures.immediateFailedFuture(new PlaybackTransport.UnavailableArtwork("Cover is unavailable"));
        }
        Bitmap cached = memory.get(uri);
        if (cached != null) return Futures.immediateFuture(cached);
        CoverRequest request = enqueue(uri);
        request.displayed = true;
        return Futures.nonCancellationPropagating(request.result);
    }

    void updateWindow(Player player) {
        int repeat = player.getRepeatMode() == Player.REPEAT_MODE_ONE ? Player.REPEAT_MODE_OFF : player.getRepeatMode();
        var item = player.getCurrentMediaItem();
        setWindow(item == null ? null : item.mediaMetadata.artworkUri,
                nearbyCovers(player.getCurrentTimeline(), player.getCurrentMediaItemIndex(), repeat, player.getShuffleModeEnabled()),
                player.getPlaybackState() == Player.STATE_READY);
    }

    static Set<Uri> nearbyCovers(Timeline timeline, int index, int repeat, boolean shuffle) {
        Set<Uri> covers = new LinkedHashSet<>();
        if (timeline.isEmpty()) return covers;
        Timeline.Window item = new Timeline.Window();
        addCover(covers, timeline, item, index);
        int previous = index;
        int next = index;
        for (int distance = 0; distance < RADIUS; distance++) {
            if (next != C.INDEX_UNSET) {
                next = timeline.getNextWindowIndex(next, repeat, shuffle);
                addCover(covers, timeline, item, next);
            }
            if (previous != C.INDEX_UNSET) {
                previous = timeline.getPreviousWindowIndex(previous, repeat, shuffle);
                addCover(covers, timeline, item, previous);
            }
        }
        return covers;
    }

    private static void addCover(Set<Uri> covers, Timeline timeline, Timeline.Window item, int index) {
        if (index == C.INDEX_UNSET) return;
        Uri uri = timeline.getWindow(index, item).mediaItem.mediaMetadata.artworkUri;
        if (PlaybackTransport.isArtworkUri(uri)) covers.add(uri);
    }

    private synchronized void setWindow(Uri current, Set<Uri> next, boolean canPrefetch) {
        if (closed || (Objects.equals(this.current, current) && window.equals(next) && this.canPrefetch == canPrefetch)) return;
        this.current = current;
        window = next;
        this.canPrefetch = canPrefetch;
        unavailable.retainAll(next);
        var requests = pending.entrySet().iterator();
        while (requests.hasNext()) {
            var entry = requests.next();
            if (!next.contains(entry.getKey())) {
                requests.remove();
                entry.getValue().cancel();
            } else {
                entry.getValue().displayed = entry.getKey().equals(current);
            }
        }
        prefetch();
    }

    synchronized void networkAvailable() {
        if (closed) return;
        pending.forEach((uri, request) -> {
            if (request.task.getDelay(TimeUnit.MILLISECONDS) > 0 && request.task.cancel(false)) schedule(uri, request, 0);
        });
        prefetch();
    }

    private void prefetch() {
        if (!canPrefetch) return;
        refreshUnavailable();
        for (Uri uri : window) {
            if (memory.get(uri) == null && !unavailable.contains(uri)) enqueue(uri);
        }
    }

    private void refreshUnavailable() {
        int current = transport.coverCacheGeneration();
        if (current == coverCacheGeneration) return;
        coverCacheGeneration = current;
        unavailable.clear();
    }

    private CoverRequest enqueue(Uri uri) {
        CoverRequest existing = pending.get(uri);
        if (existing != null) return existing;
        CoverRequest request = new CoverRequest();
        request.displayed = uri.equals(current);
        pending.put(uri, request);
        schedule(uri, request, 0);
        return request;
    }

    private void schedule(Uri uri, CoverRequest request, long delay) {
        int generation = ++request.generation;
        request.task = workers.schedule(() -> load(uri, request, generation), delay, TimeUnit.MILLISECONDS);
    }

    private void load(Uri uri, CoverRequest request, int generation) {
        synchronized (this) {
            if (pending.get(uri) != request || request.generation != generation) return;
        }
        try {
            Bitmap cover = readThumbnail(uri);
            synchronized (this) {
                if (!pending.remove(uri, request)) return;
                memory.put(uri, cover);
                request.result.set(cover);
            }
        } catch (IOException error) {
            synchronized (this) {
                if (pending.get(uri) != request) return;
                boolean retryable = !(error instanceof PlaybackTransport.UnavailableArtwork)
                        && !PlaybackTransport.isTerminalFailure(error);
                if (retryable && (request.displayed || (canPrefetch && request.failures < 2))) {
                    schedule(uri, request, PlaybackTransport.retryDelay(request.failures));
                    request.failures = Math.min(4, request.failures + 1);
                } else {
                    pending.remove(uri);
                    if (!retryable && window.contains(uri)) unavailable.add(uri);
                    request.result.setException(error);
                }
            }
        }
    }

    private Bitmap readThumbnail(Uri uri) throws IOException {
        // Unversioned custom covers can be replaced at the same URL.
        boolean onDisk = uri.getPath().startsWith("/covers/") || uri.getQueryParameter("v") != null;
        File file = new File(directory, UUID.nameUUIDFromBytes(uri.toString().getBytes(StandardCharsets.UTF_8)) + ".thumb");
        if (onDisk && file.isFile()) {
            Bitmap saved = BitmapFactory.decodeFile(file.getPath());
            if (saved != null) {
                file.setLastModified(System.currentTimeMillis());
                return saved;
            }
        }
        Bitmap cover = decode(transport.readArtwork(uri));
        if (onDisk) saveThumbnail(file, cover);
        return cover;
    }

    private static Bitmap decode(byte[] bytes) throws IOException {
        try {
            return BitmapUtil.decode(bytes, bytes.length, null, THUMBNAIL_SIZE);
        } catch (IOException | IllegalArgumentException error) {
            throw new PlaybackTransport.UnavailableArtwork("Cover could not be decoded");
        }
    }

    private void saveThumbnail(File file, Bitmap cover) {
        Path temp = null;
        try {
            Files.createDirectories(directory.toPath());
            temp = Files.createTempFile(directory.toPath(), "cover-", ".tmp");
            try (var output = Files.newOutputStream(temp)) {
                Bitmap.CompressFormat format = cover.hasAlpha() ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
                if (!cover.compress(format, 90, output)) return;
            }
            Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            synchronized (diskLock) { trimDisk(); }
        } catch (IOException ignored) {
            // The in-memory copy is still available if Android clears the cache directory.
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            }
        }
    }

    private void trimDisk() {
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".thumb"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        long retained = 0;
        for (File file : files) {
            long size = file.length();
            if (retained + size <= DISK_BYTES) retained += size;
            else file.delete();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        for (CoverRequest request : pending.values()) request.cancel();
        pending.clear();
        unavailable.clear();
        memory.evictAll();
        workers.shutdownNow();
    }

    private static final class CoverRequest {
        final SettableFuture<Bitmap> result = SettableFuture.create();
        ScheduledFuture<?> task;
        int generation;
        int failures;
        boolean displayed;

        void cancel() {
            task.cancel(true);
            result.cancel(false);
        }
    }
}
