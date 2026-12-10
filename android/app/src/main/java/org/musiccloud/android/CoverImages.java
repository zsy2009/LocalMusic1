package org.musiccloud.android;

import android.graphics.Bitmap;
import android.net.Uri;
import android.util.LruCache;
import android.widget.ImageView;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BitmapUtil;

import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@OptIn(markerClass = UnstableApi.class)
final class CoverImages implements AutoCloseable {
    private final MusicCloudApi api;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final LruCache<Uri, Bitmap> memory = new LruCache<>(24 * 1024 * 1024) {
        @Override protected int sizeOf(Uri key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    CoverImages(MusicCloudApi api) { this.api = api; }

    void show(ImageView view, String path, int placeholder) {
        Uri uri = imageUri(path);
        Object binding = view.getTag();
        if (binding instanceof Binding loaded && uri != null && uri.equals(loaded.uri)) return;
        cancel(view);
        view.setImageResource(placeholder);
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        if (uri == null) return;
        Bitmap cached = memory.get(uri);
        if (cached != null) {
            view.setTag(new Binding(uri));
            display(view, cached);
            return;
        }
        Binding next = new Binding(uri);
        next.task = new FutureTask<>(() -> {
            try {
                byte[] bytes = api.readImage(uri);
                Bitmap bitmap = BitmapUtil.decode(bytes, bytes.length, null, 512);
                if (!Thread.currentThread().isInterrupted()) memory.put(uri, bitmap);
                view.post(() -> { if (view.getTag() == next) display(view, bitmap); });
            } catch (IOException | IllegalArgumentException error) {
                view.post(() -> { if (view.getTag() == next) view.setTag(null); });
            }
            return null;
        });
        view.setTag(next);
        workers.execute(next.task);
    }

    private static void display(ImageView view, Bitmap bitmap) {
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setImageBitmap(bitmap);
    }

    void cancel(ImageView view) {
        if (view.getTag() instanceof Binding old && old.task != null) {
            old.task.cancel(true);
            workers.remove(old.task);
        }
        view.setTag(null);
    }

    void clearMemory() { memory.evictAll(); }

    @Override public void close() {
        workers.shutdownNow();
        clearMemory();
    }

    static Uri imageUri(String path) {
        Uri cover = PlaybackTransport.artworkUri(path);
        if (cover != null) return cover;
        if (path.isEmpty()) return null;
        Uri avatar = Uri.parse(path.startsWith("/") ? MusicCloudEndpoint.ORIGIN + path : path);
        String location = avatar.getPath();
        return MusicCloudEndpoint.matches(avatar) && location != null && location.startsWith("/avatars/") ? avatar : null;
    }

    private static final class Binding {
        final Uri uri;
        FutureTask<Void> task;
        Binding(Uri uri) { this.uri = uri; }
    }
}
