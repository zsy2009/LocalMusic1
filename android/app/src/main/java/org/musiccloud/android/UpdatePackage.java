package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.ResponseBody;
import okio.ByteString;

record UpdatePackage(int code, String version, String notes, String sha256, String filename, long size) {
    static final int MAX_MANIFEST = 48 * 1024;
    private static final long MAX_APK = 256L * 1024 * 1024;
    private static final String URL = MusicCloudEndpoint.ORIGIN + "/api/android/updates/";
    private static final String READY = "verified_release";
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build();

    static Call call(String path) {
        return HTTP.newCall(new Request.Builder().url(URL + path).header("Accept-Encoding", "identity").build());
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("app_updates", Context.MODE_PRIVATE);
    }

    static UpdatePackage parse(String raw) throws Exception {
        JSONObject json = new JSONObject(raw);
        int code = json.getInt("versionCode");
        String version = json.getString("versionName");
        String notes = json.getString("notes");
        String sha256 = json.getString("sha256");
        String filename = json.getString("filename");
        long size = json.getLong("size");
        if (code <= 0 || !version.matches("[0-9]{1,5}(\\.[0-9]{1,5}){2}") || notes.trim().isEmpty()
                || !sha256.matches("[0-9a-f]{64}") || !filename.matches("MusicCloud-[0-9]{8}-v[0-9.]+\\.apk")
                || !filename.endsWith("-v" + version + ".apk") || size <= 0 || size > MAX_APK) {
            throw new IOException("Invalid update metadata");
        }
        return new UpdatePackage(code, version, notes, sha256, filename, size);
    }

    String serialize() {
        return MusicCloudApi.json("versionCode", code, "versionName", version, "notes", notes,
                "sha256", sha256, "filename", filename, "size", size).toString();
    }

    private static File directory(Context context) { return new File(context.getFilesDir(), "app-update"); }

    File file(Context context) { return new File(directory(context), "release-" + code + ".apk"); }

    private static UpdatePackage stored(Context context) {
        try { return parse(preferences(context).getString(READY, "")); }
        catch (Exception ignored) { return null; }
    }

    static UpdatePackage ready(Context context) {
        UpdatePackage release = stored(context);
        if (release == null || release.code <= BuildConfig.VERSION_CODE) return null;
        File file = release.file(context);
        return file.isFile() && file.length() == release.size ? release : null;
    }

    static void cleanInstalled(Context context, int installedCode) {
        UpdatePackage release = stored(context);
        if (release != null && release.code <= installedCode) preferences(context).edit().remove(READY).apply();
        File[] files = directory(context).listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName();
                if (!name.matches("release-[0-9]{1,10}\\.apk")) continue;
                long version = Long.parseLong(name.substring(8, name.length() - 4));
                if (version <= installedCode) delete(file.toPath());
            }
        }
        File[] legacy = new File(context.getCacheDir(), "app-update").listFiles();
        if (legacy != null) {
            for (File file : legacy) {
                if (file.getName().matches("update-[0-9]+\\.apk")) delete(file.toPath());
            }
        }
    }

    void download(Context context, ResponseBody body, Call request, IntConsumer progress) throws Exception {
        Path dir = directory(context).toPath();
        Files.createDirectories(dir);
        cleanTemporary(context);
        Path temp = Files.createTempFile(dir, "download-", ".apk");
        try {
            writeVerified(body, temp, request, progress);
            verifyPackage(context, temp.toFile());
            if (request.isCanceled()) throw new IOException("Update cancelled");
            Files.move(temp, file(context).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (!preferences(context).edit().putString(READY, serialize()).commit()) {
                delete(file(context).toPath());
                throw new IOException("Could not save update metadata");
            }
            try (var older = Files.newDirectoryStream(dir, "release-*.apk")) {
                for (Path file : older) if (!file.equals(file(context).toPath())) delete(file);
            } catch (IOException ignored) { }
        } finally { delete(temp); }
    }

    static void cleanTemporary(Context context) {
        try (var abandoned = Files.newDirectoryStream(directory(context).toPath(), "download-*.apk")) {
            for (Path file : abandoned) delete(file);
        } catch (IOException ignored) { }
    }

    private void writeVerified(ResponseBody body, Path file, Call request, IntConsumer progress) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        long length = 0;
        int reported = 0;
        long nextTime = 0;
        try (var input = body.byteStream(); var output = Files.newOutputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (request.isCanceled()) throw new IOException("Update cancelled");
                length += count;
                if (length > size) throw new IOException("Update exceeds advertised size");
                hash.update(buffer, 0, count);
                output.write(buffer, 0, count);
                int percent = (int) (length * 100 / size);
                long now = android.os.SystemClock.elapsedRealtime();
                if (percent != reported && (now >= nextTime || percent == 100)) {
                    reported = percent;
                    nextTime = now + 300;
                    progress.accept(percent);
                }
            }
        }
        if (length != size || !sha256.equals(ByteString.of(hash.digest()).hex())) {
            throw new IOException("Update checksum mismatch");
        }
    }

    @SuppressWarnings("deprecation")
    private void verifyPackage(Context context, File file) throws Exception {
        PackageManager packages = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo installed = packages.getPackageInfo(context.getPackageName(), flags);
        PackageInfo update = packages.getPackageArchiveInfo(file.getAbsolutePath(), flags);
        if (update == null || !installed.packageName.equals(update.packageName) || !version.equals(update.versionName)
                || code != (Build.VERSION.SDK_INT >= 28 ? update.getLongVersionCode() : update.versionCode)
                || !Arrays.equals(signatures(installed), signatures(update))) {
            throw new IOException("Unexpected update package or signer");
        }
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signatures(PackageInfo info) throws IOException {
        Signature[] signatures = Build.VERSION.SDK_INT >= 28
                ? (info.signingInfo != null ? info.signingInfo.getApkContentsSigners() : null) : info.signatures;
        if (signatures == null || signatures.length == 0) throw new IOException("Missing package signature");
        return signatures;
    }

    private static void delete(Path file) {
        try { Files.deleteIfExists(file); } catch (IOException ignored) { }
    }
}
