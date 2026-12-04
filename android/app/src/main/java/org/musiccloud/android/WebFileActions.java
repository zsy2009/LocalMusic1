package org.musiccloud.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class WebFileActions {
    private static final int MAX_CHUNK_LENGTH = 128 * 1024;
    private final AppCompatActivity activity;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final ActivityResultLauncher<Intent> picker;
    private final ActivityResultLauncher<Intent> destination;
    private ValueCallback<Uri[]> upload;
    private Download download;
    private boolean choosingDestination;

    WebFileActions(AppCompatActivity activity) {
        this.activity = activity;
        picker = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            ValueCallback<Uri[]> callback = upload;
            upload = null;
            if (callback == null) return;
            Uri[] selected = WebChromeClient.FileChooserParams.parseResult(result.getResultCode(), result.getData());
            ArrayList<Uri> content = new ArrayList<>();
            if (selected != null) {
                for (Uri uri : selected) {
                    if (uri != null && "content".equals(uri.getScheme())) content.add(uri);
                }
            }
            callback.onReceiveValue(content.isEmpty() ? null : content.toArray(new Uri[0]));
        });
        destination = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            choosingDestination = false;
            Download file = download;
            if (file == null) return;
            Uri uri = result.getResultCode() == Activity.RESULT_OK && result.getData() != null
                    ? result.getData().getData() : null;
            if (uri == null || !"content".equals(uri.getScheme())) {
                finish(file, "cancel");
                return;
            }
            writer.execute(() -> copyToDestination(file, uri));
        });
    }

    boolean chooseFile(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (upload != null) {
            callback.onReceiveValue(null);
            return true;
        }
        upload = callback;
        try {
            picker.launch(params.createIntent().setAction(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE));
        } catch (ActivityNotFoundException error) {
            upload = null;
            callback.onReceiveValue(null);
        }
        return true;
    }

    void message(JSONObject message, JavaScriptReplyProxy reply) {
        switch (message.optString("type")) {
            case "save" -> start(message, reply);
            case "chunk" -> append(message.optString("data"), reply);
            case "finish" -> selectDestination(reply);
            case "abort" -> {
                if (!choosingDestination && download != null) finish(download, null);
            }
            default -> { }
        }
    }

    private void start(JSONObject message, JavaScriptReplyProxy reply) {
        long size = message.optLong("length", -1);
        String name = message.optString("name", "MusicCloud").replaceAll("[\\\\/\\p{Cntrl}]", "_");
        String mime = message.optString("mime");
        if (download != null || choosingDestination || size < 0 || size > activity.getCacheDir().getUsableSpace()) {
            reply(reply, "error");
            return;
        }
        if (name.trim().isEmpty()) name = "MusicCloud";
        if (!mime.matches("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+")) mime = "application/octet-stream";
        try {
            download = new Download(File.createTempFile("musiccloud-save-", ".part", activity.getCacheDir()),
                    name.substring(0, Math.min(name.length(), 240)), mime, size, reply);
            reply(reply, "ready");
        } catch (IOException error) {
            reply(reply, "error");
        }
    }

    private void append(String data, JavaScriptReplyProxy reply) {
        Download file = download;
        if (file == null || file.waiting || data.length() > MAX_CHUNK_LENGTH) {
            reply(reply, "error");
            return;
        }
        file.waiting = true;
        writer.execute(() -> {
            long written = -1;
            try {
                byte[] bytes = Base64.decode(data, Base64.NO_WRAP);
                if (bytes.length == 0 || file.received + bytes.length > file.expected) throw new IOException();
                try (FileOutputStream stream = new FileOutputStream(file.temp, true)) {
                    stream.write(bytes);
                }
                written = bytes.length;
            } catch (IOException | IllegalArgumentException ignored) { }
            long result = written;
            activity.runOnUiThread(() -> {
                if (download != file) return;
                file.waiting = false;
                if (result < 0) finish(file, "error");
                else {
                    file.received += result;
                    reply(reply, "ready");
                }
            });
        });
    }

    private void selectDestination(JavaScriptReplyProxy reply) {
        Download file = download;
        if (file == null || file.waiting || file.received != file.expected) {
            reply(reply, "error");
            return;
        }
        file.waiting = true;
        choosingDestination = true;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(file.mime).putExtra(Intent.EXTRA_TITLE, file.name);
        try {
            destination.launch(intent);
        } catch (ActivityNotFoundException error) {
            choosingDestination = false;
            finish(file, "error");
        }
    }

    private void copyToDestination(Download file, Uri uri) {
        String reply = "saved";
        try (FileInputStream input = new FileInputStream(file.temp);
             OutputStream output = activity.getContentResolver().openOutputStream(uri, "w")) {
            if (output == null) throw new IOException();
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        } catch (IOException | SecurityException error) {
            reply = "error";
        }
        String result = reply;
        activity.runOnUiThread(() -> finish(file, result));
    }

    private void finish(Download file, String result) {
        if (download != file) return;
        download = null;
        writer.execute(file.temp::delete);
        if (result != null) reply(file.reply, result);
    }

    private void reply(JavaScriptReplyProxy receiver, String value) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) receiver.postMessage(value);
    }

    void detach() {
        if (upload != null) {
            upload.onReceiveValue(null);
            upload = null;
        }
        if (download != null) finish(download, null);
    }

    void close() {
        detach();
        writer.shutdown();
    }

    private static final class Download {
        final File temp;
        final String name;
        final String mime;
        final long expected;
        final JavaScriptReplyProxy reply;
        long received;
        boolean waiting;

        Download(File temp, String name, String mime, long expected, JavaScriptReplyProxy reply) {
            this.temp = temp;
            this.name = name;
            this.mime = mime;
            this.expected = expected;
            this.reply = reply;
        }
    }
}
