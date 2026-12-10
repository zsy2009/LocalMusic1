package org.musiccloud.android;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.ByteString;

final class AppUpdates {
    private static final String URL = MusicCloudEndpoint.ORIGIN + "/api/android/updates/";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final int MAX_MANIFEST = 48 * 1024;
    private static final long MAX_APK = 256L * 1024 * 1024;
    private static final String IGNORED = "ignored_version_code";
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build();

    private final MainActivity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences preferences;
    private final File cache;
    private final ActivityResultLauncher<Intent> unknownSources;
    private final ActivityResultLauncher<Intent> installer;
    private Call request;
    private Release available;
    private AlertDialog dialog;
    private File apk;
    private boolean resumed;
    private boolean closed;
    private boolean waitingForPermission;
    private boolean installing;

    AppUpdates(MainActivity activity, Bundle state) {
        this.activity = activity;
        preferences = activity.getSharedPreferences("app_updates", MainActivity.MODE_PRIVATE);
        cache = new File(activity.getCacheDir(), "app-update");
        if (state != null) {
            String name = state.getString("update_file", "");
            if (name.matches("update-[0-9]+\\.apk")) apk = new File(cache, name);
            waitingForPermission = state.getBoolean("update_permission") && apk != null;
            installing = state.getBoolean("update_installing") && apk != null;
        }
        unknownSources = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            waitingForPermission = false;
            if (activity.getPackageManager().canRequestPackageInstalls()) present();
            else installFailed(R.string.update_install_denied);
        });
        installer = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            installing = false;
            discardApk();
        });
    }

    void check() {
        if (apk != null) return;
        request = call("latest.json");
        request.timeout().timeout(6, TimeUnit.SECONDS);
        request.enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException error) {
                main.post(() -> request = null);
            }

            @Override public void onResponse(Call call, Response response) {
                Release release = null;
                try (response) {
                    ResponseBody body = response.body();
                    if (response.isSuccessful() && body != null && !body.source().request(MAX_MANIFEST + 1L)) {
                        release = Release.parse(new JSONObject(body.source().readUtf8()));
                    }
                } catch (Exception ignored) { }
                Release result = release;
                main.post(() -> {
                    request = null;
                    if (result != null && result.code > BuildConfig.VERSION_CODE
                            && result.code != preferences.getInt(IGNORED, 0)) {
                        available = result;
                        present();
                    }
                });
            }
        });
    }

    void resume() {
        resumed = true;
        present();
    }

    void pause() { resumed = false; }

    void saveState(Bundle state) {
        if (apk != null) state.putString("update_file", apk.getName());
        state.putBoolean("update_permission", waitingForPermission);
        state.putBoolean("update_installing", installing);
    }

    void close() {
        closed = true;
        if (dialog != null) dialog.dismiss();
        if (request != null) request.cancel();
        if (activity.isFinishing() && !installing) discardApk();
    }

    private void present() {
        if (!resumed || closed || activity.isFinishing()) return;
        if (apk != null) {
            if (!waitingForPermission && !installing) install();
        } else if (available != null) {
            Release release = available;
            available = null;
            dialog = activity.ui.dialog(activity.getString(R.string.update_available))
                    .setMessage(activity.getString(R.string.update_details, BuildConfig.VERSION_NAME, release.version,
                            release.notes))
                    .setNeutralButton(R.string.update_ignore_version,
                            (ignored, choice) -> preferences.edit().putInt(IGNORED, release.code).apply())
                    .setNegativeButton(R.string.update_skip, null)
                    .setPositiveButton(R.string.update_install, (ignored, choice) -> download(release))
                    .show();
        }
    }

    private void download(Release release) {
        notice(R.string.update_downloading);
        request = call(release.sha256 + "/" + release.filename);
        request.timeout().timeout(15, TimeUnit.MINUTES);
        request.enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException error) { downloadFailed(); }

            @Override public void onResponse(Call call, Response response) {
                File file = null;
                try (response) {
                    ResponseBody body = response.body();
                    if (!response.isSuccessful() || body == null || body.contentLength() != release.size) {
                        throw new IOException("Unexpected update response");
                    }
                    Files.createDirectories(cache.toPath());
                    file = File.createTempFile("update-", ".apk", cache);
                    writeVerified(body, file, release);
                    verifyPackage(file, release);
                } catch (Exception error) {
                    if (file != null) file.delete();
                    downloadFailed();
                    return;
                }
                File verified = file;
                main.post(() -> {
                    request = null;
                    if (closed) verified.delete();
                    else {
                        apk = verified;
                        present();
                    }
                });
            }
        });
    }

    private static void writeVerified(ResponseBody body, File file, Release release) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        long length = 0;
        try (var input = body.byteStream(); var output = Files.newOutputStream(file.toPath())) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                length += count;
                if (length > release.size) throw new IOException("Update exceeds advertised size");
                hash.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
        }
        if (length != release.size || !release.sha256.equals(ByteString.of(hash.digest()).hex())) {
            throw new IOException("Update checksum mismatch");
        }
    }

    @SuppressWarnings("deprecation")
    private void verifyPackage(File file, Release release) throws Exception {
        PackageManager packages = activity.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo installed = packages.getPackageInfo(activity.getPackageName(), flags);
        PackageInfo update = packages.getPackageArchiveInfo(file.getAbsolutePath(), flags);
        if (update == null || !installed.packageName.equals(update.packageName)
                || !release.version.equals(update.versionName)
                || release.code != (Build.VERSION.SDK_INT >= 28 ? update.getLongVersionCode() : update.versionCode)
                || !Arrays.equals(signatures(installed), signatures(update))) {
            throw new IOException("Unexpected update package or signer");
        }
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signatures(PackageInfo info) throws IOException {
        Signature[] signatures = Build.VERSION.SDK_INT >= 28
                ? (info.signingInfo != null ? info.signingInfo.getApkContentsSigners() : null)
                : info.signatures;
        if (signatures == null || signatures.length == 0) throw new IOException("Missing package signature");
        return signatures;
    }

    private void install() {
        try {
            if (!apk.isFile()) throw new IOException("Update APK is missing");
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                waitingForPermission = true;
                notice(R.string.update_install_permission);
                unknownSources.launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", activity.getPackageName(), null)));
                return;
            }
            Uri content = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", apk);
            installing = true;
            installer.launch(new Intent(Intent.ACTION_VIEW).setDataAndType(content, APK_MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (IOException | RuntimeException error) {
            installFailed(R.string.update_install_unavailable);
        }
    }

    private void downloadFailed() {
        main.post(() -> {
            request = null;
            if (!closed) notice(R.string.update_download_failed);
        });
    }

    private void installFailed(int message) {
        waitingForPermission = false;
        installing = false;
        discardApk();
        notice(message);
    }

    private void discardApk() {
        if (apk != null) apk.delete();
        apk = null;
    }

    private void notice(int message) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show(); }

    private static Call call(String path) {
        return HTTP.newCall(new Request.Builder().url(URL + path).header("Accept-Encoding", "identity").build());
    }

    private record Release(int code, String version, String notes, String sha256, String filename, long size) {
        static Release parse(JSONObject json) throws Exception {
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
            return new Release(code, version, notes, sha256, filename, size);
        }
    }
}
