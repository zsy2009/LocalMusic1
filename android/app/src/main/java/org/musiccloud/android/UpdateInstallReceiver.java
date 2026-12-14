package org.musiccloud.android;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.nio.file.Files;

public final class UpdateInstallReceiver extends BroadcastReceiver {
    static final String INSTALL_FAILED = "install_failed";
    private static final String RESULT = BuildConfig.APPLICATION_ID + ".UPDATE_INSTALL_RESULT";
    private static final String SESSION = "install_session";
    private static final String VERSION = "install_version";
    private static boolean staging;
    private static Intent confirmation;

    static boolean staging() { return staging; }
    static Intent confirmation() { return confirmation; }

    static void begin(Context context, UpdatePackage release) {
        if (staging || confirmation != null) return;
        staging = true;
        Context app = context.getApplicationContext();
        new Thread(() -> stage(app, release), "MusicCloudUpdateInstaller").start();
    }

    private static void stage(Context context, UpdatePackage release) {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        var preferences = UpdatePackage.preferences(context);
        int sessionId = -1;
        try {
            int previous = preferences.getInt(SESSION, -1);
            if (previous != -1) abandon(installer, previous);
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(context.getPackageName());
            params.setSize(release.size());
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            sessionId = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                try (var output = session.openWrite("base.apk", 0, release.size())) {
                    if (Files.copy(release.file(context).toPath(), output) != release.size()) {
                        throw new IOException("Update size changed");
                    }
                    session.fsync(output);
                }
                if (!preferences.edit().putInt(SESSION, sessionId).putInt(VERSION, release.code()).commit()) {
                    throw new IOException("Could not save installation session");
                }
                Intent status = new Intent(context, UpdateInstallReceiver.class).setAction(RESULT);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent receiver = PendingIntent.getBroadcast(context, sessionId, status, flags);
                session.commit(receiver.getIntentSender());
            }
        } catch (IOException | RuntimeException failure) {
            if (sessionId != -1) abandon(installer, sessionId);
            new Handler(Looper.getMainLooper()).post(() -> retry(context, true));
        }
    }

    private static void abandon(PackageInstaller installer, int sessionId) {
        try { installer.abandonSession(sessionId); }
        catch (IllegalArgumentException | SecurityException ignored) { }
    }

    @Override public void onReceive(Context context, Intent intent) {
        var preferences = UpdatePackage.preferences(context);
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            UpdatePackage.cleanInstalled(context, BuildConfig.VERSION_CODE);
            UpdatePackage.cleanTemporary(context);
            if (preferences.getInt(VERSION, 0) <= BuildConfig.VERSION_CODE) clearState(context);
            UpdateDownloadService.clearNotification(context);
            return;
        }
        if (!RESULT.equals(intent.getAction())) return;
        int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (id == -1 || id != preferences.getInt(SESSION, -1)) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            confirmation = confirmation(intent);
            staging = false;
            if (confirmation == null) retry(context, true);
            else UpdateDownloadService.announce(context, false, false);
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            UpdatePackage.cleanInstalled(context, preferences.getInt(VERSION, BuildConfig.VERSION_CODE));
            clearState(context);
            UpdateDownloadService.clearNotification(context);
            UpdateDownloadService.announce(context, false, false);
        } else {
            retry(context, status != PackageInstaller.STATUS_FAILURE_ABORTED);
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent confirmation(Intent status) {
        return Build.VERSION.SDK_INT >= 33 ? status.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                : status.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    private static void retry(Context context, boolean error) {
        clearState(context);
        UpdatePackage release = UpdatePackage.ready(context);
        if (release != null) UpdateDownloadService.readyNotification(context, release);
        context.sendBroadcast(new Intent(UpdateDownloadService.CHANGED).setPackage(context.getPackageName())
                .putExtra(INSTALL_FAILED, error));
    }

    private static void clearState(Context context) {
        staging = false;
        confirmation = null;
        UpdatePackage.preferences(context).edit().remove(SESSION).remove(VERSION).apply();
    }
}
