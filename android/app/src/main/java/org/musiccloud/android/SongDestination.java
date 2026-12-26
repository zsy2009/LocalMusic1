package org.musiccloud.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;

import okhttp3.ResponseBody;

/** An empty tree URI selects the public Downloads folder. */
record SongDestination(String tree) {
    private static final String FOLDER = "MusicCloudDL";
    private static final String DEFAULT = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER;
    private static final String PREFS = "song_download_folders";

    static SongDestination read(Context context, long user) {
        return new SongDestination(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(Long.toString(user), ""));
    }

    void save(Context context, long user) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(Long.toString(user), tree).apply();
    }

    String label() {
        if (tree.isEmpty()) return "下载/" + FOLDER;
        String id = DocumentsContract.getTreeDocumentId(Uri.parse(tree));
        return id.startsWith("primary:") ? "内部存储/" + id.substring(8) : id.replace(':', '/');
    }

    boolean needsStoragePermission() { return tree.isEmpty() && Build.VERSION.SDK_INT < 29; }

    interface Progress {
        void update(long bytes, long total) throws IOException;
    }
    record Saved(String path, long bytes) { }

    static String filename(String title, String artist, String mime) {
        String name = (title + " - " + artist).replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_")
                .trim().replaceFirst("^\\.+", "");
        if (name.isEmpty()) name = "MusicCloud";
        // Leave room for an extension and a collision suffix even with multibyte titles.
        if (name.length() > 200) name = name.substring(0, name.offsetByCodePoints(0, 100));
        while (name.getBytes(StandardCharsets.UTF_8).length > 200) {
            name = name.substring(0, name.offsetByCodePoints(name.length(), -1));
        }
        return name + "." + NativeFiles.audioExtension(mime);
    }

    Saved write(Context context, SongDownloadStore.Item song, ResponseBody body, Progress progress) throws IOException {
        var type = body.contentType();
        if (type == null || !type.type().equals("audio")) throw new IOException("服务器未返回音频文件。");
        String mime = type.type() + "/" + type.subtype();
        String name = filename(song.title(), song.artist(), mime);
        if (needsStoragePermission()) return legacy(context, name, mime, body, progress);
        ContentResolver resolver = context.getContentResolver();
        Uri file;
        if (tree.isEmpty()) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT + "/");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        } else {
            Uri root = Uri.parse(tree);
            Uri directory = DocumentsContract.buildDocumentUriUsingTree(root, DocumentsContract.getTreeDocumentId(root));
            file = DocumentsContract.createDocument(resolver, directory, mime, name);
        }
        if (file == null) throw new IOException("无法创建文件，请重新选择下载目录。");
        boolean saved = false;
        try {
            long size = copy(body, resolver.openOutputStream(file, "w"), progress);
            progress.update(size, size);
            if (tree.isEmpty()) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                if (resolver.update(file, values, null, null) != 1) throw new IOException("文件保存失败。");
            }
            saved = true;
            // The provider may add a suffix when another track has the same name.
            try (var cursor = resolver.query(file, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
            } catch (RuntimeException ignored) { }
            return new Saved(label() + "/" + name, size);
        } finally {
            if (!saved) {
                try {
                    if (tree.isEmpty()) resolver.delete(file, null, null);
                    else DocumentsContract.deleteDocument(resolver, file);
                } catch (IOException | RuntimeException ignored) { }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private Saved legacy(Context context, String name, String mime, ResponseBody body, Progress progress) throws IOException {
        File folder = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER);
        Files.createDirectories(folder.toPath());
        File temp = File.createTempFile(".musiccloud-", ".part", folder);
        try {
            long size = copy(body, Files.newOutputStream(temp.toPath()), progress);
            int dot = name.lastIndexOf('.');
            for (int i = 0; ; i++) {
                progress.update(size, size);
                String target = i == 0 ? name : name.substring(0, dot) + " (" + i + ")" + name.substring(dot);
                File file = new File(folder, target);
                try { Files.move(temp.toPath(), file.toPath()); }
                catch (FileAlreadyExistsException taken) { continue; }
                try {
                    MediaScannerConnection.scanFile(context, new String[]{file.getPath()}, new String[]{mime}, null);
                } catch (RuntimeException ignored) { }
                return new Saved(label() + "/" + target, size);
            }
        } finally {
            temp.delete();
        }
    }

    private static long copy(ResponseBody body, OutputStream output, Progress progress) throws IOException {
        if (output == null) throw new IOException("无法写入下载目录。");
        try (output; var input = body.byteStream()) {
            long expected = body.contentLength();
            long written = 0;
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = input.read(buffer)) != -1) {
                progress.update(written, expected);
                output.write(buffer, 0, n);
                written += n;
            }
            if (written == 0 || (expected >= 0 && expected != written)) throw new IOException("下载的文件不完整。");
            return written;
        }
    }
}
