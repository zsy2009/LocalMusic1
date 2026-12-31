package org.musiccloud.android;

import android.content.ActivityNotFoundException;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.format.Formatter;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

final class CoverCacheSettings implements AutoCloseable {
    private final MainActivity activity;
    private final NativeViews ui;
    private final MusicCloudApi api;
    private final CoverCache cache;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AlertDialog management;
    private AlertDialog progress;
    private DownloadProgress download;
    private String lastDownload = "";

    CoverCacheSettings(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
        api = activity.api;
        cache = api.coverCache();
    }

    String location() {
        if (!cache.usesCard()) return "手机存储";
        return cache.locationAvailable() ? "外置 SD 卡" : "外置 SD 卡未连接或不可写";
    }

    void open() {
        if (download != null) { download.show(); return; }
        LinearLayout form = ui.form();
        TextView summary = ui.text("缓存位置 · " + location(), 14, R.color.music_on_variant);
        form.addView(summary);
        if (!lastDownload.isEmpty()) ui.add(form, ui.text(lastDownload, 14, R.color.music_on_variant), 8);
        ui.add(form, ui.button("从服务器下载封面", this::download), 12);
        ui.add(form, ui.textButton("导出封面 ZIP", this::exportZip), 0);
        ui.add(form, ui.textButton("导入封面 ZIP", this::importZip), 0);
        ui.add(form, ui.textButton("选择存储位置", this::chooseStorage), 0);
        ui.add(form, ui.textButton("清除封面缓存", this::clear), 0);
        AlertDialog dialog = ui.dialog("封面缓存").setView(ui.scroll(form)).setPositiveButton("关闭", null).show();
        worker.execute(() -> {
            try {
                CoverCache.Summary status = cache.summary();
                summary.post(() -> {
                    if (dialog.isShowing()) summary.setText(activity.getString(R.string.cover_cache_summary, location(),
                            status.count(), Formatter.formatFileSize(activity, status.bytes())));
                });
            } catch (IOException ignored) { }
        });
        dialog.setOnDismissListener(ignored -> management = null);
        management = dialog;
    }

    private void closeManagement() {
        if (management != null) management.dismiss();
    }

    private void download() {
        closeManagement();
        ui.dialog("从服务器下载封面？")
                .setMessage("缓存位置 · " + location() + "\n已缓存的封面会跳过。")
                .setPositiveButton("开始下载", (dialog, which) -> startDownload())
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void startDownload() {
        if (download != null || progress != null) return;
        MusicCloudApi.Account owner = api.activeAccount();
        DownloadProgress task = new DownloadProgress();
        download = task;
        task.show();
        worker.execute(() -> {
            String message;
            try {
                var songs = MusicCatalog.songs(task.requests.catalog(owner));
                var result = cache.download(songs, task.requests::image,
                        () -> task.stopped.get() || owner != api.activeAccount(), task.total::set,
                        value -> task.done.accumulateAndGet(value, Math::max));
                message = task.stopped.get() ? "已停止下载，已完成的封面会保留" : downloadMessage(result);
            } catch (Exception error) {
                message = task.stopped.get() ? "已停止下载，已完成的封面会保留" : MusicCloudApi.describe(error);
            }
            String result = message;
            activity.main.post(() -> {
                if (download != task || activity.isDestroyed()) return;
                task.close();
                download = null;
                activity.coversChanged();
                if (owner == api.activeAccount()) {
                    lastDownload = result;
                    activity.notify(result);
                }
            });
        });
    }

    private static String downloadMessage(CoverCache.Download result) {
        if (result.added() == 0 && result.existing() == 0 && result.errors() == 0) return "没有新增封面";
        return "已下载 " + result.added() + " 张，已缓存 " + result.existing() + " 张"
                + (result.errors() == 0 ? "" : "，失败 " + result.errors() + " 张，可再次下载");
    }

    void accountEnded() {
        lastDownload = "";
        closeManagement();
        if (download != null) {
            download.stop();
            download.close();
        }
    }

    void chooseStorage() {
        if (download != null) { download.show(); return; }
        if (progress != null) return;
        closeManagement();
        String[] places = { "手机存储", "外置 SD 卡" };
        ui.dialog("封面缓存位置").setSingleChoiceItems(places, cache.usesCard() ? 1 : 0, (dialog, index) -> {
            dialog.dismiss();
            run("切换封面缓存位置", () -> { cache.chooseStorage(index == 1); return places[index]; },
                    place -> activity.notify("封面缓存位置已设为" + place));
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void exportZip() {
        closeManagement();
        try {
            activity.files.save("MusicCloud-封面缓存.zip", "application/zip", uri -> {
                if (uri != null) run("导出封面 ZIP", () -> saveZip(uri),
                        count -> activity.notify("已导出 " + count + " 张封面"));
            });
        } catch (ActivityNotFoundException error) { activity.notify("系统文件选择器不可用。"); }
    }

    private int saveZip(Uri uri) throws IOException {
        var resolver = activity.getContentResolver();
        try (var output = resolver.openOutputStream(uri, "w")) {
            if (output == null) throw new IOException("无法写入选择的位置。");
            return cache.exportZip(output);
        } catch (IOException | RuntimeException error) {
            try { DocumentsContract.deleteDocument(resolver, uri); }
            catch (Exception ignored) { }
            throw error;
        }
    }

    private void importZip() {
        closeManagement();
        activity.files.pickOne(new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" },
                uri -> run("导入封面 ZIP", () -> {
                    try (var input = activity.getContentResolver().openInputStream(uri)) {
                        if (input == null) throw new IOException("无法读取选择的文件。");
                        return cache.importZip(input);
                    }
                }, result -> activity.notify("已导入 " + result.added() + " 张封面，已缓存 " + result.existing() + " 张")));
    }

    private void clear() {
        closeManagement();
        ui.dialog("清除封面缓存？").setMessage("将清除当前存储位置已下载的封面。")
                .setPositiveButton("清除", (dialog, which) -> run("清除封面缓存", () -> {
                    cache.clear();
                    api.clearImages();
                    return null;
                }, ignored -> {
                    lastDownload = "";
                    activity.covers.clearMemory();
                    activity.notify("已清除封面缓存");
                })).setNegativeButton(android.R.string.cancel, null).show();
    }

    private <T> void run(String title, Work<T> work, Consumer<T> success) {
        if (progress != null || download != null || activity.isDestroyed()) return;
        LinearLayout form = ui.form();
        form.addView(ui.text("正在处理…", 14, R.color.music_on_variant));
        LinearProgressIndicator bar = ui.linearProgress(R.color.music_surface_low);
        bar.setIndeterminate(true);
        ui.add(form, bar, 12);
        AlertDialog dialog = ui.dialog(title).setView(form).setCancelable(false).show();
        progress = dialog;
        worker.execute(() -> {
            try {
                T result = work.run();
                activity.main.post(() -> finish(dialog, () -> success.accept(result)));
            } catch (Exception error) {
                activity.main.post(() -> finish(dialog, () -> {
                    String message = MusicCloudApi.describe(error);
                    if ("请求失败，请检查网络后重试。".equals(message)) {
                        message = "操作失败，请检查文件、存储空间或 SD 卡连接后重试。";
                    }
                    activity.notify(message);
                }));
            }
        });
    }

    private void finish(AlertDialog dialog, Runnable report) {
        if (activity.isDestroyed() || progress != dialog) return;
        dialog.dismiss();
        progress = null;
        activity.coversChanged();
        report.run();
    }

    @Override public void close() {
        closeManagement();
        if (download != null) {
            download.stop();
            download.close();
            download = null;
        }
        if (progress != null) progress.dismiss();
        progress = null;
        worker.shutdownNow();
    }

    private interface Work<T> { T run() throws Exception; }

    private final class DownloadProgress {
        final MusicCloudApi.CoverRequests requests = api.new CoverRequests();
        final AtomicBoolean stopped = new AtomicBoolean();
        final AtomicInteger total = new AtomicInteger(-1);
        final AtomicInteger done = new AtomicInteger();
        private AlertDialog dialog;
        private TextView label;
        private LinearProgressIndicator bar;
        private final Runnable poll = this::update;

        void show() {
            if (dialog != null && dialog.isShowing()) return;
            LinearLayout form = ui.form();
            label = ui.text("正在读取服务器曲库…", 14, R.color.music_on_variant);
            form.addView(label);
            bar = ui.linearProgress(R.color.music_surface_low);
            bar.setIndeterminate(true);
            ui.add(form, bar, 12);
            AlertDialog visible = ui.dialog("下载封面").setView(form)
                    .setNegativeButton("停止下载", null)
                    .setPositiveButton("后台下载", null).show();
            dialog = visible;
            visible.setOnDismissListener(closed -> {
                if (dialog == visible) detach();
            });
            visible.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(button -> {
                stop();
                activity.main.removeCallbacks(poll);
                update();
            });
            visible.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> close());
            update();
        }

        void stop() {
            stopped.set(true);
            requests.cancel();
        }

        private void update() {
            if (dialog == null) return;
            if (stopped.get()) {
                label.setText("正在停止下载…");
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                return;
            }
            int count = total.get();
            if (count >= 0) {
                int completed = done.get();
                bar.setIndeterminate(false);
                bar.setMax(Math.max(1, count));
                bar.setProgress(completed);
                label.setText(activity.getString(R.string.cover_cache_progress, completed, count));
            }
            activity.main.postDelayed(poll, 200);
        }

        private void detach() {
            activity.main.removeCallbacks(poll);
            dialog = null;
            label = null;
            bar = null;
        }

        void close() {
            if (dialog == null) return;
            AlertDialog visible = dialog;
            detach();
            visible.dismiss();
        }
    }
}
