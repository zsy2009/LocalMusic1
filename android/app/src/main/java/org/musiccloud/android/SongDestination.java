package org.musiccloud.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

    private static final String SD = "sd:";

    // Persist the volume ID, never the ordinal. A replacement card must be selected explicitly.
    static List<String> cards(Context context) {
        List<String> result = new ArrayList<>();
        StorageManager manager = context.getSystemService(StorageManager.class);
        if (manager == null) return result;
        for (StorageVolume volume : manager.getStorageVolumes()) {
            if (volume.isPrimary() || !volume.isRemovable() || !Environment.MEDIA_MOUNTED.equals(volume.getState())) continue;
            String id = Build.VERSION.SDK_INT >= 30 ? volume.getMediaStoreVolumeName() : volume.getUuid();
            if (id != null && !id.isEmpty()) result.add(id.toLowerCase(Locale.ROOT));
        }
        return result;
    }

    static SongDestination card(String volume) { return new SongDestination(SD + volume); }
    boolean isCard() { return tree.startsWith(SD); }
    boolean custom() { return !tree.isEmpty() && !isCard(); }

    private String volumeId() {
        if (isCard()) return tree.substring(SD.length());
        if (!custom()) return null;
        Uri uri = Uri.parse(tree);
        String id = DocumentsContract.getTreeDocumentId(uri);
        if ("com.android.externalstorage.documents".equals(uri.getAuthority())
                && id.matches("(?i)[0-9a-f-]+:.*")) return id.substring(0, id.indexOf(':')).toLowerCase(Locale.ROOT);
        return null;
    }

    boolean usesCard() { return volumeId() != null; }

    String device() {
        if (usesCard()) return "外置 SD 卡";
        if (custom() && !DocumentsContract.getTreeDocumentId(Uri.parse(tree)).startsWith("primary:")) return "自选目录";
        return "手机存储";
    }

    boolean available(Context context) {
        String volume = volumeId();
        return volume == null || ((!isCard() || Build.VERSION.SDK_INT >= 29) && cards(context).contains(volume));
    }

    Uri downloadsCollection() {
        return isCard() ? MediaStore.Downloads.getContentUri(tree.substring(SD.length()))
                : MediaStore.Downloads.EXTERNAL_CONTENT_URI;
    }

    // Version 1 retained only the display path. Match only unambiguous default-folder files.
    @SuppressWarnings("deprecation")
    static java.util.Map<String, Uri> previousDownloads(Context context) {
        java.util.Map<String, Uri> files = new java.util.HashMap<>();
        if (Build.VERSION.SDK_INT < 29) {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER);
            File[] entries = dir.listFiles();
            if (entries != null) for (File file : entries) {
                if (file.isFile()) files.put(file.getName(), Uri.fromFile(file));
            }
            return files;
        }
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        try (var rows = context.getContentResolver().query(collection,
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME},
                MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.IS_PENDING + "=0",
                new String[]{DEFAULT + "/"}, null)) {
            while (rows != null && rows.moveToNext()) {
                String name = rows.getString(1);
                files.put(name, files.containsKey(name) ? null : android.content.ContentUris.withAppendedId(collection, rows.getLong(0)));
            }
        }
        return files;
    }

    static String displayName(Context context, Uri uri) {
        if ("file".equals(uri.getScheme())) return new File(uri.getPath()).getName();
        ContentResolver resolver = context.getContentResolver();
        String[] projection = {OpenableColumns.DISPLAY_NAME};
        try (var rows = DocumentsContract.isTreeUri(uri)
                ? resolver.query(uri, projection, android.os.Bundle.EMPTY, null)
                : resolver.query(uri, projection, null, null, null)) {
            if (rows != null && rows.moveToFirst() && !rows.isNull(0)) return rows.getString(0);
        } catch (RuntimeException ignored) { }
        return "";
    }

    @SuppressWarnings("deprecation")
    static boolean deleteAudio(Context context, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER);
            File file = new File(uri.getPath());
            if (!dir.equals(file.getParentFile()) || Files.isSymbolicLink(dir.toPath())
                    || Files.isSymbolicLink(file.toPath()) || !file.isFile() || !file.delete()) return false;
            try { MediaScannerConnection.scanFile(context, new String[]{file.getPath()}, null, null); }
            catch (RuntimeException ignored) { }
            return true;
        }
        ContentResolver resolver = context.getContentResolver();
        if (DocumentsContract.isTreeUri(uri)) {
            if (DocumentsContract.getTreeDocumentId(uri).equals(DocumentsContract.getDocumentId(uri))) return false;
            String type = resolver.getType(uri);
            if (type == null || !type.startsWith("audio/")) return false;
            return DocumentsContract.deleteDocument(resolver, uri);
        }
        if (Build.VERSION.SDK_INT < 29 || !"media".equals(uri.getAuthority())) return false;
        List<String> parts = uri.getPathSegments();
        if (parts.size() != 3 || !"downloads".equals(parts.get(1)) || !parts.get(2).matches("[0-9]+")) return false;
        if (!"external".equals(parts.get(0)) && !"external_primary".equals(parts.get(0))
                && !cards(context).contains(parts.get(0))) return false;
        String type = resolver.getType(uri);
        return type != null && type.startsWith("audio/") && resolver.delete(uri, null, null) == 1;
    }

    static SongDestination read(Context context, long user) {
        return new SongDestination(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(Long.toString(user), ""));
    }

    void save(Context context, long user) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(Long.toString(user), tree).apply();
    }

    String label() {
        if (tree.isEmpty()) return "下载/" + FOLDER;
        if (isCard()) return "外置 SD 卡 " + tree.substring(SD.length()) + "/下载/" + FOLDER;
        String id = DocumentsContract.getTreeDocumentId(Uri.parse(tree));
        return id.startsWith("primary:") ? "内部存储/" + id.substring(8) : id.replace(':', '/');
    }

    boolean needsStoragePermission() { return tree.isEmpty() && Build.VERSION.SDK_INT < 29; }

    interface Progress {
        void update(long bytes, long total) throws IOException;
    }
    record Saved(String path, long bytes, Uri uri) { }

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
        if (!available(context)) throw new FileNotFoundException("外置 SD 卡未连接或不可写。");
        if (!custom()) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT + "/");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            file = resolver.insert(downloadsCollection(), values);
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
            if (!custom()) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                if (resolver.update(file, values, null, null) != 1) throw new IOException("文件保存失败。");
            }
            saved = true;
            // The provider may add a suffix when another track has the same name.
            String actualName = displayName(context, file);
            if (!actualName.isEmpty()) name = actualName;
            return new Saved(label() + "/" + name, size, file);
        } finally {
            if (!saved) {
                try {
                    if (!custom()) resolver.delete(file, null, null);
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
                return new Saved(label() + "/" + target, size, Uri.fromFile(file));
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
