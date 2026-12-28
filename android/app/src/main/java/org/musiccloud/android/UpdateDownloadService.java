package org.musiccloud.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;

public final class UpdateDownloadService extends Service {
    static final String CHANGED = BuildConfig.APPLICATION_ID + ".UPDATE_CHANGED";
    static final String COMPLETED = "completed";
    static final String DOWNLOAD_FAILED = "download_failed";
    static final String OPEN_UPDATES = "open_updates";
    private static final String CHANNEL = "app_updates";
    private static final int NOTIFICATION = 5249;
    private static final String RELEASE = "release";

    private static Progress progress;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Call download;

    static Progress progress() { return progress; }

    static void start(Context context, UpdatePackage release) {
        ContextCompat.startForegroundService(context, new Intent(context, UpdateDownloadService.class)
                .putExtra(RELEASE, release.serialize()));
    }

    static void cancel(Context context) { context.stopService(new Intent(context, UpdateDownloadService.class)); }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (download != null) return START_NOT_STICKY;
        UpdatePackage release;
        try { release = UpdatePackage.parse(intent == null ? "" : intent.getStringExtra(RELEASE)); }
        catch (Exception invalid) { stopSelf(); return START_NOT_STICKY; }
        if (release.code() <= BuildConfig.VERSION_CODE) { stopSelf(); return START_NOT_STICKY; }
        progress = new Progress(release, 0);
        startForeground(NOTIFICATION, progressNotification(this, progress));
        announce(this, false, false);
        download = UpdatePackage.call(release.sha256() + "/" + release.filename());
        download.timeout().timeout(15, TimeUnit.MINUTES);
        download.enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException error) { main.post(() -> finish(call, null)); }

            @Override public void onResponse(Call call, Response response) {
                try (response) {
                    var body = response.body();
                    if (!response.isSuccessful() || body == null || body.contentLength() != release.size()) {
                        throw new IOException("Unexpected update response");
                    }
                    release.download(UpdateDownloadService.this, body, call,
                            percent -> main.post(() -> update(call, release, percent)));
                } catch (Exception error) {
                    onFailure(call, new IOException(error));
                    return;
                }
                main.post(() -> finish(call, release));
            }
        });
        return START_NOT_STICKY;
    }

    private void update(Call call, UpdatePackage release, int percent) {
        if (download != call) return;
        progress = new Progress(release, percent);
        notify(this, progressNotification(this, progress));
        announce(this, false, false);
    }

    private void finish(Call call, UpdatePackage release) {
        if (download != call) return;
        download = null;
        progress = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (release != null) readyNotification(this, release);
        announce(this, release != null, release == null);
        stopSelf();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        if (download != null) {
            download.cancel();
            finish(download, null);
        } else stopSelf();
    }

    @Override public void onDestroy() {
        if (download != null) {
            download.cancel();
            download = null;
            progress = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            announce(this, false, false);
        }
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    static void announce(Context context, boolean completed, boolean failed) {
        context.sendBroadcast(new Intent(CHANGED).setPackage(context.getPackageName())
                .putExtra(COMPLETED, completed).putExtra(DOWNLOAD_FAILED, failed));
    }

    private static Notification progressNotification(Context context, Progress progress) {
        Notification.Builder builder = builder(context).setContentTitle(context.getString(R.string.update_downloading))
                .setContentText(progress.percent == 100 ? context.getString(R.string.update_verifying)
                        : context.getString(R.string.update_progress, progress.release.version(), progress.percent))
                .setOngoing(true).setProgress(100, progress.percent, false);
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }

    static void readyNotification(Context context, UpdatePackage release) {
        notify(context, builder(context).setContentTitle(context.getString(R.string.update_ready, release.version()))
                .setContentText(context.getString(R.string.update_ready_detail)).setAutoCancel(false)
                .addAction(new Notification.Action.Builder(null, context.getString(R.string.update_install_ready),
                        openUpdates(context)).build()).build());
    }

    static void clearNotification(Context context) {
        context.getSystemService(NotificationManager.class).cancel(NOTIFICATION);
    }

    private static Notification.Builder builder(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_music_note)
                .setColor(ThemeColors.current(context).color(R.color.music_primary))
                .setContentIntent(openUpdates(context)).setOnlyAlertOnce(true).setShowWhen(false);
    }

    private static PendingIntent openUpdates(Context context) {
        Intent intent = new Intent(context, MainActivity.class).putExtra(OPEN_UPDATES, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, NOTIFICATION, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @SuppressLint("MissingPermission")
    private static void notify(Context context, Notification notification) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        var manager = context.getSystemService(NotificationManager.class);
        if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION, notification);
    }

    record Progress(UpdatePackage release, int percent) { }
}
