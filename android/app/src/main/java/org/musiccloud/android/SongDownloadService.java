package org.musiccloud.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Call;

public final class SongDownloadService extends Service {
    static final String OPEN = "open_song_downloads";
    private static final String CHANNEL = "song_downloads";
    private static final int NOTICE = 5250;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static volatile SongDownloadService running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable sessionChanged = () -> main.post(() -> {
        if (!valid()) stopSelf();
    });
    private MusicCloudApi api;
    private MusicCloudApi.Account account;
    private SongDownloadStore store;
    private long user;
    private volatile Transfer current;
    private volatile boolean stopped;
    private Notification.Builder notification;
    private final Set<Long> granted = ConcurrentHashMap.newKeySet();
    private final Object signal = new Object();
    private volatile String waiting = "";
    // Foreground activity only. Background requests are surfaced through the notification.
    static java.util.function.LongConsumer consentPrompt;
    private boolean onFreeWifi;
    private ConnectivityManager connectivity;
    private final ConnectivityManager.NetworkCallback changes = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { refreshRoute(); }
        @Override public void onLost(Network network) { refreshRoute(); }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { refreshRoute(); }
    };

    static void policyChanged(long owner) {
        var service = running;
        if (service == null || owner != service.user) return;
        service.granted.clear();
        service.refreshRoute();
    }

    static String waiting(long owner) {
        var service = running;
        return service != null && service.user == owner && service.valid() ? service.waiting : "";
    }

    private static final String CONSENT = "等待 Wi-Fi 或本次授权";

    static boolean needsConsent(long owner) { return CONSENT.equals(waiting(owner)); }

    static void queueChanged(long owner) {
        var service = running;
        if (service != null && service.user == owner) service.wake();
    }

    private void wake() {
        synchronized (signal) { signal.notifyAll(); }
    }

    private void refreshRoute() {
        Transfer transfer = current;
        if (transfer != null && !transfer.saving && !permitted(transfer)) transfer.cancel();
        wake();
    }

    private boolean permitted(Transfer transfer) {
        DownloadNetwork.Route now = DownloadNetwork.current(this);
        return transfer.network.equals(now.network())
                && now.allowed(DownloadNetwork.read(this, user), granted.contains(transfer.id));
    }

    private void waitForNetwork(DownloadNetwork.Route blocked, SongDownloadStore.Item item) {
        String text = blocked.network() == null ? "等待网络连接" :
                DownloadNetwork.read(this, user) == DownloadNetwork.ASK ? CONSENT : "等待非计费 Wi-Fi";
        boolean prompt = onFreeWifi && CONSENT.equals(text);
        if (prompt) onFreeWifi = false;
        waiting = text;
        main.post(() -> {
            if (!valid() || !waiting.equals(text)) return;
            if (prompt && consentPrompt != null) consentPrompt.accept(user);
            var info = notification.setContentTitle(text).setContentText("点击查看下载队列")
                    .setProgress(0, 0, false).build();
            getSystemService(NotificationManager.class).notify(NOTICE, info);
        });
        if (!store.pending(user, item.id())) { waiting = ""; return; }
        synchronized (signal) {
            if (valid() && DownloadNetwork.current(this).equals(blocked)
                    && !blocked.allowed(DownloadNetwork.read(this, user), granted.contains(item.id()))) {
                try { signal.wait(30000); }
                catch (InterruptedException stop) { stopped = true; }
            }
        }
        waiting = "";
    }

    static void start(Context context, long user) {
        start(context, user, new long[0]);
    }

    static void start(Context context, long user, long[] once) {
        ContextCompat.startForegroundService(context, new Intent(context, SongDownloadService.class)
                .putExtra("user", user).putExtra("once", once));
    }

    static void pause(Context context) {
        SongDownloadService service = running;
        if (service != null) service.interrupt();
        context.stopService(new Intent(context, SongDownloadService.class));
    }

    static boolean active(long user) {
        SongDownloadService service = running;
        return service != null && service.user == user && service.valid();
    }

    static Transfer transfer(long user) {
        SongDownloadService service = running;
        return service != null && service.user == user ? service.current : null;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        api = MusicCloudApi.get(this);
        account = api.activeAccount();
        api.watchAccount(sessionChanged);
        store = SongDownloadStore.get(this);
        connectivity = getSystemService(ConnectivityManager.class);
        connectivity.registerDefaultNetworkCallback(changes, main);
        refreshRoute();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "歌曲下载", NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, MainActivity.class).putExtra(OPEN, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        notification = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_music_note)
                .setColor(ThemeColors.current(this).color(R.color.music_primary))
                .setOngoing(true).setOnlyAlertOnce(true).setContentTitle("歌曲下载")
                .setContentIntent(PendingIntent.getActivity(this, NOTICE, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        long requested = intent == null ? 0 : intent.getLongExtra("user", 0);
        if (user == 0) user = requested;
        if (requested != user || !valid()) { stopSelf(); return START_NOT_STICKY; }
        running = this;
        long[] once = intent.getLongArrayExtra("once");
        if (once != null && DownloadNetwork.read(this, user) == DownloadNetwork.ASK) {
            for (long id : once) granted.add(id);
        }
        refreshRoute();
        startForeground(NOTICE, notification.setContentText("正在读取下载队列…").build());
        // Each start gets a final queue check, including additions racing the last download.
        worker.execute(() -> {
            try { drain(); }
            catch (RuntimeException error) { message("无法更新下载记录，请检查可用空间。"); }
            finally { main.post(() -> stopSelfResult(startId)); }
        });
        return START_NOT_STICKY;
    }

    private boolean valid() {
        return !stopped && account != null && account == api.activeAccount() && user > 0 && user == account.userId;
    }

    private void drain() {
        while (valid()) {
            SongDownloadStore.Item item = store.next(user);
            if (item == null) return;
            DownloadNetwork.Route selected = DownloadNetwork.current(this);
            if (!selected.allowed(DownloadNetwork.read(this, user), granted.contains(item.id()))) {
                waitForNetwork(selected, item);
                continue;
            }
            onFreeWifi = selected.freeWifi();
            Transfer transfer = new Transfer(item.id(), selected.network());
            SongPartial part = new SongPartial(this, user, item.id());
            current = transfer;
            try {
                if (!valid() || !store.pending(user, item.id())) continue;
                SongDestination folder = SongDestination.read(this, user);
                if (!folder.available(this)) {
                    message("外置 SD 卡未连接或不可写。请插卡或更改下载位置后继续。");
                    return;
                }
                part.receive((offset, validator) -> {
                    if (!valid() || transfer.cancelled || !permitted(transfer)) {
                        transfer.cancel();
                        throw new InterruptedIOException();
                    }
                    return api.downloadSong(account, item.song(), item.quality(), selected.network(),
                            offset, validator, transfer::track);
                }, item.quality(), (bytes, total) -> {
                    if (!valid() || transfer.cancelled) throw new InterruptedIOException();
                    update(transfer, item.title(), bytes, total);
                });
                transfer.saving = true;
                try (var body = part.body()) {
                    var saved = folder.write(this, item, body, (bytes, total) -> {
                        if (!valid() || transfer.cancelled) throw new InterruptedIOException();
                    });
                    store.completed(user, item, saved, part.quality());
                    part.clear();
                }
            } catch (Exception failure) {
                if (!valid() || transfer.cancelled || !selected.equals(DownloadNetwork.current(this))) continue;
                boolean offline = failure instanceof java.net.UnknownHostException
                        || failure instanceof java.net.ConnectException;
                boolean full = failure.getMessage() != null && failure.getMessage().contains("ENOSPC");
                boolean folderError = failure instanceof SecurityException || failure instanceof java.io.FileNotFoundException;
                String detail = folderError ? "无法访问下载目录，请重新选择。"
                        : full ? "存储空间不足。" : MusicCloudApi.describe(failure);
                store.finish(user, item.id(), SongDownloadStore.FAILED, detail, 0);
                if (folderError || full || offline) {
                    message(detail + " 其余任务已暂停。");
                    return;
                }
            } finally {
                current = null;
                if (!store.pending(user, item.id())) granted.remove(item.id());
                if (store.removed(user, item.id())) part.clear();
            }
        }
    }

    private void update(Transfer transfer, String title, long bytes, long total) {
        transfer.bytes = bytes;
        transfer.total = total;
        long now = SystemClock.uptimeMillis();
        if (now - transfer.lastUpdate < 800 && transfer.lastUpdate != 0) return;
        transfer.lastUpdate = now;
        main.post(() -> {
            if (!valid() || transfer != current) return;
            int percent = transfer.percent();
            var info = notification.setContentTitle("正在下载 · " + title)
                    .setContentText(percent < 0 ? "查看下载管理" : percent + "% · 查看下载管理")
                    .setProgress(100, Math.max(0, percent), percent < 0).build();
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager.areNotificationsEnabled()) manager.notify(NOTICE, info);
        });
    }

    private void message(String text) {
        main.post(() -> {
            if (valid()) android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
        });
    }

    private void interrupt() {
        stopped = true;
        wake();
        Transfer transfer = current;
        if (transfer != null) transfer.cancel();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        interrupt();
        stopSelf();
    }

    @Override public void onDestroy() {
        interrupt();
        if (running == this) running = null;
        connectivity.unregisterNetworkCallback(changes);
        api.unwatchAccount(sessionChanged);
        main.removeCallbacksAndMessages(null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    static final class Transfer {
        final long id;
        volatile long bytes;
        private volatile long total = -1;
        private volatile Call call;
        private volatile boolean cancelled;
        private volatile boolean saving;
        private long lastUpdate;

        final Network network;
        Transfer(long id, Network network) { this.id = id; this.network = network; }
        int percent() { return total > 0 ? (int) Math.min(100, bytes * 100 / total) : -1; }

        void track(Call request) {
            call = request;
            if (cancelled) request.cancel();
        }

        void cancel() {
            cancelled = true;
            Call active = call;
            if (active != null) active.cancel();
        }
    }
}
