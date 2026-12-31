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

import java.util.ArrayList;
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
    private TextView networkMode;
    private AlertDialog metered;
    private boolean checkingQueue;
    private AlertDialog overview;
    private TextView musicPlace, coverPlace;
    private Runnable refreshUsage;
    private int usageRequest;
    private String legacyCard;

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

    String locations() {
        return "音乐 · " + folder().device() + "    封面 · " + activity.coverSettings.location();
    }

    void refreshLocations() {
        SongDestination destination = folder();
        if (panel != null) panel.path.setText(destination.label());
        if (overview == null) return;
        networkMode.setText(DownloadNetwork.read(activity, user()).label);
        String path = destination.label();
        if (destination.tree().isEmpty()) path = "手机存储/" + path;
        if (!destination.available(activity)) path += "（未连接或不可写）";
        musicPlace.setText(path);
        coverPlace.setText(activity.coverSettings.location());
        if (refreshUsage != null) refreshUsage.run();
    }

    void readIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(SongDownloadService.OPEN, false)) {
            intent.removeExtra(SongDownloadService.OPEN);
            open();
            if (SongDownloadService.needsConsent(user())) askForQueue(user());
        }
    }

    void confirm(List<MusicCatalog.Song> songs, String quality, Runnable accepted) {
        if (songs.isEmpty()) { activity.notify("没有选中的歌曲"); return; }
        long owner = user();
        long bytes = 0;
        int unknown = 0;
        for (var song : songs) {
            if (song.estimatedBytes() == 0) unknown++;
            else bytes += song.estimatedBytes();
        }
        ui.dialog(songs.size() == 1 ? "下载歌曲" : "批量下载 " + songs.size() + " 首歌曲")
                .setMessage("音质 · " + AudioQuality.UNKNOWN.label(quality) + "\n保存到 · " + folder().label()
                        + "\n下载网络 · " + DownloadNetwork.read(activity, owner).label
                        + "\n预计流量 · " + estimate(bytes, unknown)
                        + "\n\n按曲库码率和时长估算，已下载原声或正在排队的歌曲会跳过。")
                .setPositiveButton("开始下载", (d, which) -> {
                    if (owner == user()) enqueue(songs, quality, accepted);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    void single(MusicCatalog.Song song, String quality) {
        confirm(Collections.singletonList(song), quality, () -> { });
    }

    private void enqueue(List<MusicCatalog.Song> songs, String quality, Runnable accepted) {
        long owner = user();
        if (owner == 0) return;
        withPermission(() -> activity.request(account -> store.enqueue(owner, songs, quality), added -> {
            accepted.run();
            if (added > 0) activity.notify("已加入下载队列 " + added + " 首，可在「我的」查看");
            else { activity.notify("歌曲已下载或正在排队"); open(); return; }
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
        DownloadNetwork.Route route = DownloadNetwork.current(activity);
        if (DownloadNetwork.read(activity, owner) == DownloadNetwork.ASK && route.network() != null && !route.freeWifi()) {
            askForQueue(owner);
        } else launch(owner, new long[0]);
    }

    private String estimate(long bytes, int unknown) {
        if (unknown == 0) return "约 " + size(bytes);
        return bytes == 0 ? "大小未知" : "约 " + size(bytes) + "，另有 " + unknown + " 首大小未知";
    }

    private void chooseNetwork() {
        long owner = user();
        DownloadNetwork[] modes = DownloadNetwork.values();
        String[] labels = { "仅非计费 Wi-Fi（默认）", "使用移动数据前询问", "Wi-Fi 和移动数据均可" };
        ui.dialog("歌曲下载网络").setSingleChoiceItems(labels, DownloadNetwork.read(activity, owner).ordinal(),
                (dialog, index) -> {
                    dialog.dismiss();
                    if (owner != user()) return;
                    modes[index].save(activity, owner);
                    if (networkMode != null) networkMode.setText(modes[index].label);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private record Pending(long id, long song, long remaining) { }

    void askForQueue(long owner) {
        if (owner == 0 || owner != user() || checkingQueue || metered != null) return;
        checkingQueue = true;
        activity.request(account -> {
            List<Pending> tasks = new ArrayList<>();
            for (Item item : store.items(owner)) {
                if (item.state() != QUEUED) continue;
                long remaining = new SongPartial(activity, owner, item.id()).remaining(-1);
                tasks.add(new Pending(item.id(), item.song(), remaining));
            }
            return tasks;
        }, tasks -> {
            checkingQueue = false;
            if (tasks.isEmpty() || owner != user()) return;
            if (DownloadNetwork.read(activity, owner) != DownloadNetwork.ASK
                    || DownloadNetwork.current(activity).freeWifi()) {
                launch(owner, new long[0]);
                return;
            }
            long total = 0;
            int unknown = 0;
            long[] ids = new long[tasks.size()];
            for (int i = 0; i < ids.length; i++) {
                Pending task = tasks.get(i);
                ids[i] = task.id();
                long bytes = task.remaining() < 0 ? activity.estimatedSongBytes(task.song()) : task.remaining();
                if (bytes <= 0 && task.remaining() != 0) unknown++;
                else total += bytes;
            }
            metered = ui.dialog("允许本次使用移动数据？")
                    .setMessage("当前队列共 " + ids.length + " 首，预计剩余流量 " + estimate(total, unknown)
                            + "。\n\n移动网络或计费热点可能产生费用。仅授权上述任务，暂停后需重新确认。")
                    .setNegativeButton("等待 Wi-Fi", (d, i) -> launch(owner, new long[0]))
                    .setPositiveButton("本次允许", (d, i) -> launch(owner, ids))
                    .setOnDismissListener(d -> metered = null).show();
        }, error -> { checkingQueue = false; activity.notify(error); });
    }

    private void launch(long owner, long[] once) {
        if (owner != user() || owner == 0) return;
        try { SongDownloadService.start(activity, owner, once); }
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
        if (metered != null) metered.dismiss();
        checkingQueue = false;
        if (overview != null) overview.dismiss();
        if (panel != null) panel.dialog.dismiss();
        panel = null;
        pickingFor = 0;
        afterPermission = null;
    }

    private String size(long bytes) { return Formatter.formatFileSize(activity, bytes); }

    private record Storage(Usage music, CoverCache.Summary covers) { }

    private TextView placeRow(LinearLayout form, String label, Runnable change) {
        LinearLayout line = ui.row();
        line.setMinimumHeight(ui.dp(56));
        LinearLayout labels = ui.column();
        labels.addView(ui.text(label, 15, R.color.music_on_surface));
        TextView value = ui.text("", 13, R.color.music_primary);
        NativeViews.truncate(value, 2);
        ui.add(labels, value, 2);
        line.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        line.addView(ui.text("更改 ›", 14, R.color.music_primary));
        ui.clickable(line, change);
        ui.add(form, line, 10);
        return value;
    }

    void storage() {
        long owner = user();
        if (owner == 0 || overview != null) return;
        LinearLayout form = ui.form();
        TextView total = ui.text("正在统计…", 22, R.color.music_on_surface);
        TextView info = ui.text("当前账号的本地音乐与设备封面缓存", 13, R.color.music_on_variant);
        form.addView(total);
        ui.add(form, info, 4);
        networkMode = placeRow(form, "歌曲下载网络", this::chooseNetwork);
        ui.add(form, ui.text("计费热点按移动数据处理。仅影响歌曲下载，不改变播放、预加载和封面设置。", 12, R.color.music_on_variant), 2);
        musicPlace = placeRow(form, "音乐下载位置", this::changeFolder);
        TextView music = ui.textButton("正在统计本地音乐…", () -> {});
        music.setEnabled(false);
        ui.add(form, music, 2);
        ui.add(form, ui.textButton("下载队列与记录", () -> {
            overview.dismiss();
            open();
        }), 0);
        coverPlace = placeRow(form, "封面缓存位置", activity.coverSettings::chooseStorage);
        TextView covers = ui.textButton("管理封面缓存", () -> {
            overview.dismiss();
            activity.coverSettings.open();
        });
        ui.add(form, covers, 2);
        ui.add(form, ui.text("更改下载位置只影响新任务和未开始的任务。切换封面位置会迁移可读取的封面。", 12, R.color.music_on_variant), 8);
        AlertDialog dialog = ui.dialog("下载与缓存").setView(ui.scroll(form)).setPositiveButton("关闭", null).show();
        overview = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (overview == dialog) {
                overview = null;
                networkMode = musicPlace = coverPlace = null;
                refreshUsage = null;
            }
        });
        refreshUsage = () -> loadUsage(dialog, owner, total, info, music, covers);
        refreshLocations();
    }

    private void loadUsage(AlertDialog dialog, long owner, TextView total, TextView info, TextView music, TextView covers) {
        int request = ++usageRequest;
        activity.request(account -> {
            CoverCache.Summary summary = null;
            try { summary = activity.api.coverCache().summary(); }
            catch (java.io.IOException ignored) { }
            return new Storage(store.usage(owner, 0), summary);
        }, data -> {
            if (request != usageRequest || !dialog.isShowing() || owner != user()) return;
            Usage usage = data.music();
            var cache = data.covers();
            total.setText(size(usage.bytes() + (cache == null ? 0 : cache.bytes())));
            String detail = cache == null ? "仅统计当前账号的本地音乐，封面缓存暂不可用" : "当前账号的本地音乐与设备封面缓存";
            if (usage.unavailable() > 0) detail += "\n" + usage.unavailable() + " 个文件缺失或不可读，未计入";
            info.setText(detail);
            music.setText("本地音乐 · " + usage.files().size() + " 个 · " + size(usage.bytes()) + "  ›");
            music.setEnabled(!usage.files().isEmpty());
            music.setOnClickListener(v -> {
                dialog.dismiss();
                pickFiles(owner, usage.files(), true);
            });
            covers.setText("封面缓存 · " + (cache == null ? "暂不可用" : size(cache.bytes())) + "  ›");

        }, error -> {
            if (request == usageRequest && dialog.isShowing()) total.setText("无法统计存储占用");
        });
    }

    void removeLocal(long song) { removeLocal(song, null); }

    private void removeLocal(long song, Item history) {
        long owner = user();
        if (owner == 0) return;
        activity.request(account -> store.usage(owner, song), usage -> {
            if (owner != user()) return;
            List<AudioFile> files = usage.files();
            if (history != null) files.removeIf(file -> file.downloadId() != history.id()
                    && !(file.downloadId() == 0 && !file.path().isEmpty() && history.detail().endsWith("/" + file.path())
                    && history.bytes() == file.local().bytes() && history.quality().equals(file.local().quality())));
            if (files.isEmpty()) activity.notify("本地文件已移除或无法访问");
            else if (files.size() == 1) confirmDelete(owner, files, false, null);
            else pickFiles(owner, files, false);
        });
    }

    private void pickFiles(long owner, List<AudioFile> files, boolean overview) {
        CharSequence[] labels = new CharSequence[files.size()];
        for (int i = 0; i < files.size(); i++) {
            AudioFile file = files.get(i);
            int split = file.path().lastIndexOf('/');
            String name = file.path().isEmpty() ? "歌曲 #" + file.song() : file.path().substring(split + 1);
            String folder = split < 0 ? "" : "\n" + file.path().substring(0, split);
            labels[i] = name + "\n" + size(file.local().bytes()) + " · "
                    + AudioQuality.UNKNOWN.label(file.local().quality()) + folder;
        }
        boolean[] checked = new boolean[files.size()];
        AlertDialog picker = ui.dialog("本地音乐").setMultiChoiceItems(labels, checked, null)
                .setNegativeButton("取消", null).setNeutralButton("全选", null).setPositiveButton("删除", null).show();
        var list = picker.getListView();
        var all = picker.getButton(AlertDialog.BUTTON_NEUTRAL);
        var delete = picker.getButton(AlertDialog.BUTTON_POSITIVE);
        delete.setTextColor(ui.color(R.color.music_error));
        delete.setEnabled(false);
        Runnable update = () -> {
            int count = list.getCheckedItemCount();
            all.setText(count == files.size() ? "取消全选" : "全选");
            delete.setEnabled(count > 0);
            delete.setText(count == 0 ? "删除" : "删除 (" + count + ")");
        };
        list.setOnItemClickListener((parent, row, position, id) -> {
            checked[position] = list.isItemChecked(position);
            update.run();
        });
        all.setOnClickListener(v -> {
            boolean select = list.getCheckedItemCount() != files.size();
            java.util.Arrays.fill(checked, select);
            for (int i = 0; i < files.size(); i++) list.setItemChecked(i, select);
            update.run();
        });
        delete.setOnClickListener(v -> {
            List<AudioFile> selected = new ArrayList<>();
            for (int i = 0; i < checked.length; i++) if (checked[i]) selected.add(files.get(i));
            if (!selected.isEmpty()) confirmDelete(owner, selected, overview, picker);
        });
    }

    private void confirmDelete(long owner, List<AudioFile> selected, boolean overview, AlertDialog picker) {
        long bytes = selected.stream().mapToLong(file -> file.local().bytes()).sum();
        String target = selected.size() == 1 ? selected.get(0).path() : "已选择 " + selected.size() + " 个文件";
        var confirm = ui.dialog("删除本地音乐？")
                .setMessage(target + "\n预计释放 " + size(bytes)
                        + "。文件将从设备删除，无法撤销。云端曲库、收藏和歌单不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除文件", (d, which) -> {
                    if (owner != user()) return;
                    if (picker != null) picker.dismiss();
                    if (selected.size() > 1) activity.notify("正在删除 " + selected.size() + " 个文件…");
                    activity.request(account -> {
                        long freed = 0;
                        int deleted = 0;
                        for (AudioFile file : selected) {
                            if (activity.api.activeAccount() != account || Thread.currentThread().isInterrupted()) break;
                            if (store.deleteFile(owner, file)) {
                                freed += file.local().bytes();
                                deleted++;
                            }
                        }
                        int failed = selected.size() - deleted;
                        return "已删除 " + deleted + " 个文件，释放 " + size(freed)
                                + (failed == 0 ? "" : "，" + failed + " 个未删除，请检查文件或目录权限");
                    }, message -> {
                        activity.notify(message);
                        if (overview && owner == user()) storage();
                    });
                }).show();
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(R.color.music_error));
    }

    private void changeFolder() {
        SongDestination current = folder();
        String[] places = {"手机存储", "外置 SD 卡", "自选文件夹"};
        int selected = current.isCard() || (android.os.Build.VERSION.SDK_INT < 29
                && current.usesCard()) ? 1 : current.custom() ? 2 : 0;
        ui.dialog("音乐下载位置").setSingleChoiceItems(places, selected, (dialog, index) -> {
            dialog.dismiss();
            if (index == 0) setFolder(new SongDestination(""));
            else if (index == 1) chooseCard();
            else pickFolder(current.custom() ? Uri.parse(current.tree()) : null, null);
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void chooseCard() {
        List<String> volumes = SongDestination.cards(activity);
        if (volumes.isEmpty()) {
            activity.notify("未检测到可写的外置 SD 卡，已保留原下载位置。");
            return;
        }
        if (volumes.size() == 1) useCard(volumes.get(0));
        else ui.dialog("选择外置 SD 卡").setItems(volumes.toArray(new String[0]),
                (dialog, index) -> useCard(volumes.get(index))).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void useCard(String volume) {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            setFolder(SongDestination.card(volume));
        } else {
            activity.notify("请在外置 SD 卡上选择音乐保存目录。");
            pickFolder(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                    volume.toUpperCase(java.util.Locale.ROOT) + ":"), volume);
        }
    }

    private void pickFolder(Uri initial, String card) {
        pickingFor = user();
        legacyCard = card;
        try { choose.launch(initial); }
        catch (ActivityNotFoundException unavailable) {
            pickingFor = 0;
            legacyCard = null;
            activity.notify("系统文件选择器不可用。");
        }
    }

    private void picked(Uri uri) {
        String expected = legacyCard;
        long owner = pickingFor;
        pickingFor = 0;
        legacyCard = null;
        if (uri == null || user() == 0 || user() != owner || !DocumentsContract.isTreeUri(uri)) return;
        if (expected != null && (!"com.android.externalstorage.documents".equals(uri.getAuthority())
                || !DocumentsContract.getTreeDocumentId(uri).regionMatches(true, 0, expected + ":", 0, expected.length() + 1))) {
            activity.notify("未选择指定的 SD 卡，已保留原下载位置。");
            return;
        }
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
        activity.storageChanged();
        activity.notify("下载目录已设为 " + next.label());
    }

    private final class Panel extends BaseAdapter implements Runnable {
        final long owner;
        final TextView path = ui.text(folder().label(), 14, R.color.music_primary);
        final TextView summary = ui.text("正在读取记录…", 14, R.color.music_on_variant);
        final TextView allow = ui.textButton("本次授权", () -> askForQueue(user()));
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
            LinearLayout stats = ui.row();
            stats.addView(summary, new LinearLayout.LayoutParams(0, WRAP, 1));
            stats.addView(ui.textButton("下载与缓存", SongDownloadSettings.this::storage));
            ui.add(form, stats, 4);
            LinearLayout buttons = ui.row();
            buttons.addView(pause, new LinearLayout.LayoutParams(0, WRAP, 1));
            buttons.addView(allow, new LinearLayout.LayoutParams(0, WRAP, 1));
            allow.setVisibility(View.GONE);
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
            allow.setVisibility(SongDownloadService.needsConsent(owner) ? View.VISIBLE : View.GONE);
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
            if (item.state() == DONE) prompt.setPositiveButton("删除本地文件", (d, which) -> removeLocal(item.song(), item));
            if (item.state() == FAILED) prompt.setPositiveButton("重试", (d, which) -> retry(item.id()));
            prompt.show();
        }

        private String status(Item item) {
            if (item.state() == FAILED) return "失败 · " + item.detail();
            if (item.state() == DONE) return "已完成 · " + Formatter.formatFileSize(activity, item.bytes());
            var current = SongDownloadService.transfer(owner);
            if (!active) return "已暂停";
            String wait = SongDownloadService.waiting(owner);
            if (!wait.isEmpty()) return wait;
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
