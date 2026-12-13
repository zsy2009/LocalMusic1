package org.musiccloud.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.LruCache;
import android.widget.ImageView;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BitmapUtil;

import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@OptIn(markerClass = UnstableApi.class)
final class CoverImages implements AutoCloseable {
    private static final int MAX_DECODE_EDGE = 2048;
    private final MusicCloudApi api;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final LruCache<ImageKey, Bitmap> memory = new LruCache<>(24 * 1024 * 1024) {
        @Override protected int sizeOf(ImageKey key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    CoverImages(MusicCloudApi api) { this.api = api; }

    void show(ImageView view, String path, int placeholder) {
        show(view, path, placeholder, view.getLayoutParams().width);
    }

    void show(ImageView view, String path, int placeholder, int sizePx) {
        Uri uri = imageUri(path);
        ImageKey key = uri == null || sizePx <= 0 ? null : new ImageKey(uri, sizePx);
        Object binding = view.getTag();
        if (binding instanceof Binding loaded && loaded.key.equals(key)) return;
        cancel(view);
        view.setImageResource(placeholder);
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        if (key == null) return;
        Binding next = new Binding(key);
        view.setTag(next);
        Bitmap cached = memory.get(key);
        if (cached != null) {
            display(view, cached);
            return;
        }
        next.task = new FutureTask<>(() -> {
            try {
                byte[] bytes = api.readImage(uri);
                Bitmap bitmap = decode(bytes, sizePx);
                if (!Thread.currentThread().isInterrupted()) memory.put(key, bitmap);
                view.post(() -> { if (view.getTag() == next) display(view, bitmap); });
            } catch (IOException | IllegalArgumentException error) {
                view.post(() -> { if (view.getTag() == next) view.setTag(null); });
            }
            return null;
        });
        workers.execute(next.task);
    }

    private static Bitmap decode(byte[] bytes, int sizePx) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        int shortEdge = Math.min(options.outWidth, options.outHeight);
        int longEdge = Math.max(options.outWidth, options.outHeight);
        if (shortEdge <= 0) throw new IOException("Could not read image dimensions");
        int sample = 1;
        // CENTER_CROP needs enough pixels on the shorter side to fill the square view.
        while (shortEdge / sample / 2 >= sizePx || longEdge / sample > MAX_DECODE_EDGE) {
            sample *= 2;
        }
        options.inJustDecodeBounds = false;
        options.inSampleSize = sample;
        return BitmapUtil.decode(bytes, bytes.length, options, C.LENGTH_UNSET);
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

    private record ImageKey(Uri uri, int sizePx) { }

    private static final class Binding {
        final ImageKey key;
        FutureTask<Void> task;
        Binding(ImageKey key) { this.key = key; }
    }
}
