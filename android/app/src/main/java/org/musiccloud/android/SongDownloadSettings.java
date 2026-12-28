package org.musiccloud.android;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.util.Collections;
import java.util.List;

import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;
import static org.musiccloud.android.SongDownloadStore.*;

final class SongDownloadSettings {
    private final MainActivity activity;
    private final NativeViews ui;
    private final SongDownloadStore store;
    private final ActivityResultLauncher<Uri> choose;
    private final ActivityResultLauncher<String> permission;
    private Runnable afterPermission;
    private long pickingFor;
    private Panel panel;

    SongDownloadSettings(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
        store = SongDownloadStore.get(activity);
        choose = activity.registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), this::picked);
        permission = activity.registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            Runnable action = afterPermission;
            afterPermission = null;
            if (action == null) return;
            if (granted) action.run();
            else {
                activity.notify("未获得存储权限，可在下载管理中选择其他目录。");
                open();
            }
        });
    }

    private long user() { return activity.profile == null ? 0 : activity.profile.optLong("UserID"); }
    private SongDestination folder() { return SongDestination.read(activity, user()); }

    void readIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(SongDownloadService.OPEN, false)) {
            intent.removeExtra(SongDownloadService.OPEN);
            open();
        }
    }

    void confirm(List<MusicCatalog.Song> songs, String quality, Runnable accepted) {
        if (songs.isEmpty()) { activity.notify("没有选中的歌曲"); return; }
        long owner = user();
        ui.dialog("批量下载 " + songs.size() + " 首歌曲")
                .setMessage("音质 · " + AudioQuality.UNKNOWN.label(quality) + "\n保存到 · " + folder().label()
                        + "\n\n同一音质的排队任务会自动跳过。")
                .setPositiveButton("开始下载", (d, which) -> {
                    if (owner == user()) enqueue(songs, quality, accepted);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    void single(MusicCatalog.Song song, String quality) {
        enqueue(Collections.singletonList(song), quality, () -> { });
    }

    private void enqueue(List<MusicCatalog.Song> songs, String quality, Runnable accepted) {
        long owner = user();
        if (owner == 0) return;
        withPermission(() -> activity.request(account -> store.enqueue(owner, songs, quality), added -> {
            accepted.run();
            if (added > 0) activity.notify("已加入下载队列 " + added + " 首，可在「我的」查看");
            else { activity.notify("歌曲已在下载队列中"); open(); return; }
            start(owner);
        }));
    }

    private void withPermission(Runnable action) {
        if (!folder().needsStoragePermission() || ContextCompat.checkSelfPermission(activity,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            action.run();
        } else if (afterPermission == null) {
            afterPermission = action;
            permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
    }

    private void start(long owner) {
        if (owner != user() || owner == 0) return;
        try { SongDownloadService.start(activity, owner); }
        catch (IllegalStateException | SecurityException blocked) {
            activity.notify("已保留队列，请在下载管理中点继续下载。");
        }
    }

    void open() {
        if (panel != null || user() == 0) return;
        panel = new Panel(user());
        panel.show();
    }

    void close() {
        if (panel != null) panel.dialog.dismiss();
        panel = null;
        pickingFor = 0;
        afterPermission = null;
    }

    private void changeFolder() {
        SongDestination current = folder();
        ui.dialog("下载目录").setMessage("当前目录 · " + current.label()
                        + "\n\n新目录对尚未开始的任务生效，已下载的歌曲会保留在原处。")
                .setPositiveButton("选择文件夹", (d, which) -> {
                    pickingFor = user();
                    try { choose.launch(current.tree().isEmpty() ? null : Uri.parse(current.tree())); }
                    catch (ActivityNotFoundException unavailable) { activity.notify("系统文件选择器不可用。"); }
                })
                .setNeutralButton("恢复默认", (d, which) -> setFolder(new SongDestination("")))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void picked(Uri uri) {
        if (uri == null || user() == 0 || user() != pickingFor || !DocumentsContract.isTreeUri(uri)) return;
        pickingFor = 0;
        try {
            activity.getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            setFolder(new SongDestination(uri.toString()));
        } catch (SecurityException | IllegalArgumentException blocked) {
            activity.notify("无法保留该目录的写入权限，请选择其他文件夹。");
        }
    }

    private void setFolder(SongDestination next) {
        if (user() == 0) return;
        next.save(activity, user());
        if (panel != null) panel.path.setText(next.label());
        activity.notify("下载目录已设为 " + next.label());
    }

    private final class Panel extends BaseAdapter implements Runnable {
        final long owner;
        final TextView path = ui.text(folder().label(), 14, R.color.music_primary);
        final TextView summary = ui.text("正在读取记录…", 14, R.color.music_on_variant);
        final TextView pause = ui.textButton("继续下载", this::toggle);
        final TextView retry = ui.textButton("重试失败", () -> retry(0));
        AlertDialog dialog;
        List<Item> items = Collections.emptyList();
        long revision = -1;
        boolean loading;
        boolean active;

        Panel(long owner) { this.owner = owner; }

        void show() {
            LinearLayout form = ui.column();
            form.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0);
            LinearLayout directory = ui.row();
            LinearLayout labels = ui.column();
            labels.addView(ui.text("下载目录", 15, R.color.music_on_surface));
            NativeViews.truncate(path, 2);
            labels.addView(path);
            directory.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
            directory.addView(ui.text("更改 ›", 15, R.color.music_primary));
            directory.setMinimumHeight(ui.dp(56));
            ui.clickable(directory, SongDownloadSettings.this::changeFolder);
            form.addView(directory);
            ui.add(form, summary, 8);
            LinearLayout buttons = ui.row();
            buttons.addView(pause, new LinearLayout.LayoutParams(0, WRAP, 1));
            buttons.addView(retry, new LinearLayout.LayoutParams(0, WRAP, 1));
            pause.setVisibility(View.GONE);
            retry.setVisibility(View.GONE);
            ui.add(form, buttons, 4);
            ListView list = new ListView(activity);
            ui.styleListView(list);
            list.setDivider(null);
            list.setAdapter(this);
            list.setOnItemClickListener((parent, row, position, id) -> details(getItem(position)));
            int height = Math.min(ui.dp(360), activity.getResources().getDisplayMetrics().heightPixels / 2);
            form.addView(list, new LinearLayout.LayoutParams(FILL, height, 1));
            dialog = ui.dialog("下载管理").setView(form).setPositiveButton("关闭", null)
                    .setNeutralButton("清空已完成", null).show();
            var clear = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            clear.setEnabled(false);
            clear.setOnClickListener(v -> ui.dialog("清空已完成的下载记录？")
                    .setMessage("已保存的歌曲文件会保留，排队中和失败的任务也会保留。")
                    .setPositiveButton("清空记录", (d, which) -> activity.request(account -> store.clearCompleted(owner),
                            count -> activity.notify("已清空 " + count + " 条记录")))
                    .setNegativeButton(android.R.string.cancel, null).show());
            dialog.setOnDismissListener(ignored -> {
                activity.main.removeCallbacks(this);
                if (panel == this) panel = null;
            });
            run();
        }

        @Override public void run() {
            if (panel != this || owner != user()) return;
            long version = store.revision();
            boolean running = SongDownloadService.active(owner);
            if (active != running) {
                active = running;
                pause.setText(active ? "暂停全部" : "继续下载");
                notifyDataSetChanged();
            }
            if (!loading && revision != version) {
                loading = true;
                activity.request(account -> store.items(owner), data -> {
                    if (panel != this) return;
                    revision = version;
                    loading = false;
                    items = data;
                    int pending = 0, failed = 0;
                    for (Item item : data) {
                        if (item.state() == QUEUED) pending++;
                        if (item.state() == FAILED) failed++;
                    }
                    int done = data.size() - pending - failed;
                    summary.setText(data.isEmpty() ? "暂无下载记录。长按歌曲可批量下载。"
                            : "未完成 " + pending + " · 失败 " + failed + " · 已完成 " + done);
                    pause.setVisibility(pending > 0 ? View.VISIBLE : View.GONE);
                    retry.setVisibility(failed > 0 ? View.VISIBLE : View.GONE);
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(done > 0);
                    notifyDataSetChanged();
                }, error -> {
                    revision = version;
                    loading = false;
                    summary.setText("无法读取下载记录");
                });
            } else if (active) notifyDataSetChanged();
            activity.main.postDelayed(this, 500);
        }

        private void toggle() {
            if (SongDownloadService.active(owner)) SongDownloadService.pause(activity);
            else withPermission(() -> start(owner));
        }

        private void retry(long id) {
            withPermission(() -> activity.request(account -> store.retry(owner, id), count -> {
                if (count > 0) start(owner);
                else activity.notify("相同歌曲已在下载队列中");
            }));
        }

        private void details(Item item) {
            var prompt = ui.dialog(item.title()).setMessage(item.artist() + "\n" + AudioQuality.UNKNOWN.label(item.quality())
                    + "\n\n" + status(item) + (item.state() == DONE ? "\n" + item.detail() : ""))
                    .setNegativeButton("关闭", null);
            if (item.state() != DONE) {
                prompt.setNeutralButton(item.state() == FAILED ? "移除记录" : "取消下载", (d, which) -> {
                    activity.request(account -> {
                        int removed = store.remove(owner, item.id());
                        var task = SongDownloadService.transfer(owner);
                        if (removed > 0 && task != null && task.id == item.id()) task.cancel();
                        return removed;
                    }, removed -> { });
                });
            }
            if (item.state() == FAILED) prompt.setPositiveButton("重试", (d, which) -> retry(item.id()));
            prompt.show();
        }

        private String status(Item item) {
            if (item.state() == FAILED) return "失败 · " + item.detail();
            if (item.state() == DONE) return "已完成 · " + Formatter.formatFileSize(activity, item.bytes());
            var current = SongDownloadService.transfer(owner);
            if (!active) return "已暂停";
            if (current == null || item.id() != current.id) return "排队中";
            return "正在下载 · " + (current.percent() < 0 ? Formatter.formatFileSize(activity, current.bytes)
                    : current.percent() + "%");
        }

        @Override public int getCount() { return items.size(); }
        @Override public Item getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return getItem(position).id(); }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = ui.column();
                row.setPadding(0, ui.dp(10), 0, ui.dp(10));
                TextView name = ui.text("", 16, R.color.music_on_surface);
                NativeViews.truncate(name, 1);
                row.addView(name);
                TextView detail = ui.text("", 13, R.color.music_on_variant);
                NativeViews.truncate(detail, 2);
                ui.add(row, detail, 3);
                LinearProgressIndicator bar = ui.linearProgress(R.color.music_surface_low);
                ui.add(row, bar, 6);
            }
            Item item = getItem(position);
            ((TextView) row.getChildAt(0)).setText(activity.getString(R.string.download_track, item.title(), item.artist()));
            TextView line = (TextView) row.getChildAt(1);
            line.setText(status(item));
            line.setTextColor(ui.color(item.state() == FAILED ? R.color.music_error : R.color.music_on_variant));
            LinearProgressIndicator bar = (LinearProgressIndicator) row.getChildAt(2);
            var current = SongDownloadService.transfer(owner);
            boolean show = active && current != null && current.id == item.id() && current.percent() >= 0;
            bar.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) bar.setProgress(current.percent());
            return row;
        }
    }
}
