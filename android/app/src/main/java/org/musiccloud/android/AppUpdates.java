package org.musiccloud.android;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;

final class AppUpdates {
    private static final String IGNORED = "ignored_version_code";
    private static final String ASKED_NOTIFICATIONS = "asked_update_notifications";
    private final MainActivity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences preferences;
    private final ActivityResultLauncher<Intent> unknownSources;
    private final ActivityResultLauncher<String> notificationPermission;
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { updateChanged(intent); }
    };

    private Call request;
    private UpdatePackage available;
    private UpdatePackage pendingDownload;
    private AlertDialog dialog;
    private LinearProgressIndicator progressBar;
    private TextView progressText;
    private boolean resumed;
    private boolean closed;
    private boolean openRequested;
    private boolean manualCheck;
    private boolean offered;
    private boolean waitingForPermission;
    private boolean installRequested;

    AppUpdates(MainActivity activity, Bundle state) {
        this.activity = activity;
        preferences = UpdatePackage.preferences(activity);
        UpdatePackage.cleanInstalled(activity, BuildConfig.VERSION_CODE);
        readIntent(activity.getIntent());
        if (state != null) {
            waitingForPermission = state.getBoolean("update_permission");
            installRequested = state.getBoolean("update_install_requested");
            try { pendingDownload = UpdatePackage.parse(state.getString("update_pending_download", "")); }
            catch (Exception ignored) { }
        }
        unknownSources = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            waitingForPermission = false;
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                installRequested = false;
                notice(R.string.update_install_denied);
                openRequested = true;
            }
            present();
        });
        notificationPermission = activity.registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            UpdatePackage release = pendingDownload;
            pendingDownload = null;
            if (release != null && !closed && !activity.isFinishing()) startDownload(release);
        });
        ContextCompat.registerReceiver(activity, changes, new IntentFilter(UpdateDownloadService.CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    void readIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(UpdateDownloadService.OPEN_UPDATES, false)) {
            intent.removeExtra(UpdateDownloadService.OPEN_UPDATES);
            openRequested = true;
            present();
        }
    }

    void check() {
        UpdatePackage ready = UpdatePackage.ready(activity);
        if (ready != null) {
            UpdateDownloadService.readyNotification(activity, ready);
        } else if (UpdateDownloadService.progress() == null) check(false);
    }

    private void check(boolean userInitiated) {
        manualCheck |= userInitiated;
        if (request != null) return;
        request = UpdatePackage.call("latest.json");
        request.timeout().timeout(6, TimeUnit.SECONDS);
        request.enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException error) { checked(call, null); }

            @Override public void onResponse(Call call, Response response) {
                UpdatePackage release = null;
                try (response) {
                    var body = response.body();
                    if (response.isSuccessful() && body != null && !body.source().request(UpdatePackage.MAX_MANIFEST + 1L)) {
                        release = UpdatePackage.parse(body.source().readUtf8());
                    }
                } catch (Exception ignored) { }
                checked(call, release);
            }
        });
    }

    private void checked(Call call, UpdatePackage release) {
        main.post(() -> {
            if (closed || request != call) return;
            request = null;
            boolean manual = manualCheck;
            manualCheck = false;
            if (release == null || release.code() <= BuildConfig.VERSION_CODE) {
                if (manual) notice(release == null ? R.string.update_check_failed : R.string.update_latest);
                return;
            }
            if (manual || release.code() != preferences.getInt(IGNORED, 0)) {
                available = release;
                if (manual) openRequested = true;
                present();
            }
        });
    }

    void open() {
        openRequested = true;
        present();
    }

    void resume() { resumed = true; present(); }
    void pause() { resumed = false; }

    void saveState(Bundle state) {
        state.putBoolean("update_permission", waitingForPermission);
        state.putBoolean("update_install_requested", installRequested);
        if (pendingDownload != null) state.putString("update_pending_download", pendingDownload.serialize());
    }

    void cancelDownload() { UpdateDownloadService.cancel(activity); }

    void close() {
        if (closed) return;
        closed = true;
        dismiss();
        if (request != null) request.cancel();
        main.removeCallbacksAndMessages(null);
        activity.unregisterReceiver(changes);
    }

    private void present() {
        if (!resumed || closed || activity.isFinishing()) return;
        if (installRequested) { install(); return; }
        if (openRequested) {
            openRequested = false;
            showOptions();
        } else if (dialog == null && available != null && !offered && UpdatePackage.ready(activity) == null
                && UpdateDownloadService.progress() == null) showAvailable(available);
    }

    private void showOptions() {
        UpdateDownloadService.Progress progress = UpdateDownloadService.progress();
        UpdatePackage ready = UpdatePackage.ready(activity);
        if (progress != null) showProgress(progress);
        else if (ready != null) showReady(ready);
        else if (available != null) showAvailable(available);
        else {
            notice(R.string.update_checking);
            check(true);
        }
    }

    private void showAvailable(UpdatePackage release) {
        offered = true;
        SpannableStringBuilder details = new SpannableStringBuilder(
                activity.getString(R.string.update_details, BuildConfig.VERSION_NAME, release.version(), ""));
        details.append(MessageScreens.markdown(release.notes()));
        show(activity.ui.dialog(activity.getString(R.string.update_available))
                .setMessage(details)
                .setNeutralButton(R.string.update_ignore_version,
                        (ignored, choice) -> preferences.edit().putInt(IGNORED, release.code()).apply())
                .setNegativeButton(R.string.update_skip, null)
                .setPositiveButton(R.string.update_install, (ignored, choice) -> download(release)).create());
    }

    private void download(UpdatePackage release) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED && !preferences.getBoolean(ASKED_NOTIFICATIONS, false)) {
            preferences.edit().putBoolean(ASKED_NOTIFICATIONS, true).apply();
            pendingDownload = release;
            try { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS); return; }
            catch (RuntimeException unavailable) { pendingDownload = null; }
        }
        startDownload(release);
    }

    private void startDownload(UpdatePackage release) {
        if (UpdateDownloadService.progress() != null) { showOptions(); return; }
        try {
            UpdateDownloadService.start(activity, release);
            showProgress(new UpdateDownloadService.Progress(release, 0));
        } catch (RuntimeException error) { notice(R.string.update_download_failed); }
    }

    private void showProgress(UpdateDownloadService.Progress value) {
        LinearLayout form = activity.ui.form();
        TextView label = activity.ui.text("", 14, R.color.music_on_variant);
        LinearProgressIndicator bar = activity.ui.linearProgress(R.color.music_surface_low);
        form.addView(label);
        activity.ui.add(form, bar, 12);
        show(activity.ui.dialog(activity.getString(R.string.update_downloading)).setView(form)
                .setNegativeButton(R.string.update_cancel_download, (ignored, choice) -> cancelDownload())
                .setPositiveButton(R.string.update_download_background, null).create());
        progressText = label;
        progressBar = bar;
        progress(value);
    }

    private void progress(UpdateDownloadService.Progress value) {
        if (progressBar == null) return;
        progressBar.setProgress(value.percent());
        progressText.setText(value.percent() == 100 ? activity.getString(R.string.update_verifying)
                : activity.getString(R.string.update_progress, value.release().version(), value.percent()));
    }

    private void showReady(UpdatePackage release) {
        show(activity.ui.dialog(activity.getString(R.string.update_ready, release.version()))
                .setMessage(R.string.update_ready_detail)
                .setPositiveButton(R.string.update_install_ready, (ignored, choice) -> requestInstall())
                .setNegativeButton(android.R.string.cancel, null).create());
    }

    private void requestInstall() {
        installRequested = true;
        present();
    }

    private void install() {
        if (waitingForPermission) return;
        UpdatePackage release = UpdatePackage.ready(activity);
        if (release == null) {
            installRequested = false;
            return;
        }
        try {
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                waitingForPermission = true;
                notice(R.string.update_install_permission);
                unknownSources.launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", activity.getPackageName(), null)));
                return;
            }
            Intent confirmation = UpdateInstallReceiver.confirmation();
            if (confirmation != null) {
                installRequested = false;
                activity.startActivity(confirmation);
            } else if (!UpdateInstallReceiver.staging()) {
                UpdateInstallReceiver.begin(activity, release);
            }
        } catch (RuntimeException error) {
            installRequested = false;
            waitingForPermission = false;
            notice(R.string.update_install_unavailable);
            showReady(release);
        }
    }

    private void updateChanged(Intent intent) {
        if (closed || activity.isFinishing()) return;
        UpdateDownloadService.Progress value = UpdateDownloadService.progress();
        if (value != null) { progress(value); return; }
        if (progressBar != null) dismiss();
        if (intent.getBooleanExtra(UpdateDownloadService.DOWNLOAD_FAILED, false)) notice(R.string.update_download_failed);
        if (intent.hasExtra(UpdateInstallReceiver.INSTALL_FAILED)) {
            installRequested = false;
            if (intent.getBooleanExtra(UpdateInstallReceiver.INSTALL_FAILED, false)) {
                notice(R.string.update_install_unavailable);
                openRequested = true;
            }
        }
        if (intent.getBooleanExtra(UpdateDownloadService.COMPLETED, false)) {
            if (resumed) requestInstall();
        } else present();
    }

    private void show(AlertDialog next) {
        dismiss();
        dialog = next;
        next.setOnDismissListener(ignored -> {
            if (dialog == next) { dialog = null; progressText = null; progressBar = null; }
        });
        next.show();
    }

    private void dismiss() {
        AlertDialog old = dialog;
        dialog = null;
        progressText = null;
        progressBar = null;
        if (old != null) old.dismiss();
    }

    private void notice(int message) {
        if (resumed) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
