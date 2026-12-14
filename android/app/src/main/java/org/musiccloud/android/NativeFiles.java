package org.musiccloud.android;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

final class NativeFiles {
    private final ContentResolver resolver;
    private final AppCompatActivity activity;
    private final ActivityResultLauncher<String[]> open;
    private final ActivityResultLauncher<String[]> openOne;
    private final ActivityResultLauncher<Intent> create;
    private Consumer<List<Uri>> selection;
    private Consumer<Uri> destination;
    private Consumer<Uri> singleSelection;

    NativeFiles(AppCompatActivity activity) {
        this.activity = activity;
        resolver = activity.getContentResolver();
        open = activity.registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), files -> {
            var callback = selection;
            selection = null;
            if (callback != null) callback.accept(files == null ? Collections.emptyList() : files);
        });
        openOne = activity.registerForActivityResult(new ActivityResultContracts.OpenDocument(), file -> {
            var callback = singleSelection;
            singleSelection = null;
            if (callback != null && file != null) callback.accept(file);
        });
        create = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            var callback = destination;
            destination = null;
            Intent data = result.getData();
            if (callback != null) callback.accept(result.getResultCode() == Activity.RESULT_OK && data != null ? data.getData() : null);
        });
    }

    void pickOne(String[] types, Consumer<Uri> callback) {
        if (singleSelection != null) return;
        singleSelection = callback;
        try { openOne.launch(types); }
        catch (android.content.ActivityNotFoundException error) {
            singleSelection = null;
            Toast.makeText(activity, "系统文件选择器不可用。", Toast.LENGTH_SHORT).show();
        }
    }

    void pick(String[] types, Consumer<List<Uri>> callback) {
        if (selection != null) return;
        selection = callback;
        try { open.launch(types); }
        catch (android.content.ActivityNotFoundException error) {
            selection = null;
            Toast.makeText(activity, "系统文件选择器不可用。", Toast.LENGTH_SHORT).show();
        }
    }

    void save(String name, String type, Consumer<Uri> callback) {
        if (destination != null) {
            callback.accept(null);
            return;
        }
        destination = callback;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type.isEmpty() ? "application/octet-stream" : type).putExtra(Intent.EXTRA_TITLE, name);
        try { create.launch(intent); }
        catch (android.content.ActivityNotFoundException error) {
            destination = null;
            throw error;
        }
    }

    String name(Uri uri) {
        try (var cursor = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) { }
        return "attachment";
    }

    private long size(Uri uri) {
        try (var cursor = resolver.query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getLong(0);
        } catch (RuntimeException ignored) { }
        return -1;
    }

    void attach(MultipartBody.Builder data, String field, Uri uri, long limit) throws IOException {
        String type = resolver.getType(uri);
        MediaType media = type != null ? MediaType.parse(type) : MediaType.get("application/octet-stream");
        long size = size(uri);
        if (size > limit) throw new IOException("文件大小超出限制。");
        data.addFormDataPart(field, name(uri), new RequestBody() {
            @Override public MediaType contentType() { return media; }
            @Override public long contentLength() { return size; }

            @Override public void writeTo(BufferedSink sink) throws IOException {
                try (InputStream input = resolver.openInputStream(uri)) {
                    if (input == null) throw new IOException("无法读取选择的文件。");
                    long written = 0;
                    int read;
                    byte[] buffer = new byte[32 * 1024];
                    while ((read = input.read(buffer)) != -1) {
                        written += read;
                        if (written > limit) throw new IOException("文件大小超出限制。");
                        sink.write(buffer, 0, read);
                    }
                }
            }
        });
    }

    void copy(File source, Uri target) throws IOException {
        try (var output = resolver.openOutputStream(target, "w")) {
            if (output == null) throw new IOException("无法写入选择的位置。");
            Files.copy(source.toPath(), output);
        }
    }

    static Download stage(Response response, File cache, String name, boolean audio, long maximum) throws IOException {
        try (response) {
            var body = response.body();
            if (body == null || body.contentLength() > maximum) throw new IOException("文件大小超出限制。");
            String type = body.contentType() == null ? "application/octet-stream"
                    : body.contentType().type() + "/" + body.contentType().subtype();
            File file = File.createTempFile("musiccloud-download-", ".tmp", cache);
            try (var input = body.byteStream(); var output = Files.newOutputStream(file.toPath())) {
                byte[] bytes = new byte[32 * 1024];
                long total = 0;
                int count;
                while ((count = input.read(bytes)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("下载已结束。");
                    total += count;
                    if (total > maximum) throw new IOException("文件大小超出限制。");
                    output.write(bytes, 0, count);
                }
                if (total == 0 || (body.contentLength() >= 0 && body.contentLength() != total)) throw new IOException("下载的文件不完整。");
                String filename = name.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", "_").trim();
                if (filename.isEmpty()) filename = audio ? "MusicCloud" : "attachment";
                return new Download(file, audio ? filename + "." + audioExtension(type) : filename, type);
            } catch (IOException | RuntimeException error) {
                Files.deleteIfExists(file.toPath());
                throw error;
            }
        }
    }

    private static String audioExtension(String mime) {
        return switch (mime) {
            case "audio/mpeg" -> "mp3";
            case "audio/mp4", "audio/x-m4a" -> "m4a";
            case "audio/wav", "audio/x-wav", "audio/vnd.wave" -> "wav";
            case "audio/flac", "audio/x-flac" -> "flac";
            case "audio/aac" -> "aac";
            case "audio/aiff", "audio/x-aiff" -> "aiff";
            case "audio/ogg", "application/ogg" -> "ogg";
            case "audio/opus" -> "opus";
            case "audio/x-ms-wma" -> "wma";
            default -> "audio";
        };
    }

    record Download(File file, String name, String mime) { }
}
