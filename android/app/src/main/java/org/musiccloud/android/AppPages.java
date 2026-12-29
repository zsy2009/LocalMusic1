package org.musiccloud.android;

import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;

import okhttp3.MultipartBody;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.MusicCloudApi.text;

final class AppPages {
    private final MainActivity activity;
    private final NativeViews ui;
    private final MusicCloudApi api;
    final MessageScreens messages;

    AppPages(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
        api = activity.api;
        messages = new MessageScreens(activity);
    }

    void newPlaylist(LongConsumer created) {
        LinearLayout fields = ui.form();
        var name = ui.field("歌单名称", InputType.TYPE_CLASS_TEXT, "");
        ui.add(fields, name, 0);
        ui.formDialog("新建歌单", fields, "创建", dialog -> {
            String title = NativeViews.value(name).trim();
            if (title.isEmpty()) { name.setError("请输入歌单名称"); return; }
            activity.submit(dialog, owner -> api.post(owner, "/api/playlists", json("name", title)), result -> {
                long id = result.optLong("playlist_id");
                activity.playlistsChanged(id);
                if (created == null) activity.notify("歌单已创建");
                else created.accept(id);
            });
        });
    }

    void deletePlaylist(MusicCatalog.Playlist list) {
        ui.dialog("删除歌单？").setMessage(list.name())
                .setPositiveButton("删除", (dialog, index) -> activity.request(owner -> {
                    api.delete(owner, "/api/playlists/" + list.id());
                    return list.id();
                }, activity::playlistDeleted)).setNegativeButton(android.R.string.cancel, null).show();
    }

    void addToPlaylist(MusicCatalog.Song song) {
        choosePlaylist(id -> addSong(id, song));
    }

    void choosePlaylist(LongConsumer selected) {
        activity.request(owner -> MusicCatalog.playlists(api.list(owner, "/api/playlists")), items -> {
            String[] labels = new String[items.size() + 1];
            for (int i = 0; i < items.size(); i++) labels[i] = items.get(i).name();
            labels[items.size()] = "新建歌单";
            ui.dialog("加入歌单").setItems(labels, (dialog, choice) -> {
                if (choice == items.size()) newPlaylist(selected);
                else selected.accept(items.get(choice).id());
            }).setNegativeButton(android.R.string.cancel, null).show();
        });
    }

    private void addSong(long playlistId, MusicCatalog.Song song) {
        activity.request(owner -> api.post(owner, "/api/playlists/" + playlistId + "/songs", json("song_id", song.id())), result -> {
            activity.playlistsChanged(playlistId);
            activity.notify("已加入歌单");
        });
    }

    void stats() {
        activity.request(owner -> api.get(owner, "/api/stats/summary"), result -> {
            LinearLayout fields = ui.form();
            statsGroup(fields, "常听歌曲", result.optJSONArray("top_songs"), "title");
            statsGroup(fields, "常听歌手", result.optJSONArray("top_artists"), "name");
            ui.dialog("听歌统计").setView(ui.scroll(fields)).setPositiveButton(android.R.string.ok, null).show();
        });
    }

    private void statsGroup(LinearLayout fields, String title, JSONArray items, String name) {
        ui.add(fields, ui.title(title, 17), 8);
        if (items == null || items.length() == 0) {
            ui.add(fields, ui.text("暂无记录", 14, R.color.music_on_variant), 4);
            return;
        }
        for (JSONObject item : objects(items)) {
            ui.add(fields, ui.text(text(item, name) + " · " + item.optInt("play_count") + " 次", 15, R.color.music_on_surface), 8);
        }
    }

    void songInfo(MusicCatalog.Song song) {
        activity.request(owner -> api.get(owner, "/api/song_info/" + song.id()), info -> {
            List<String> details = new ArrayList<>();
            details.add(song.subtitle());
            if (song.durationMs() > 0) details.add("时长 " + MusicCatalog.clock(song.durationMs()));
            String codec = text(info, "codec_name");
            if (!codec.isEmpty()) details.add("格式 " + codec.toUpperCase(Locale.ROOT));
            if (info.optInt("sample_rate") > 0) details.add("采样率 " + info.optInt("sample_rate") + " Hz");
            if (info.optInt("bit_rate") > 0) details.add("比特率 " + info.optInt("bit_rate") / 1000 + " kbps");
            if (info.optInt("bits_per_sample") > 0) details.add("位深 " + info.optInt("bits_per_sample") + " bit");
            ui.dialog(song.title()).setMessage(String.join("\n", details)).setPositiveButton(android.R.string.ok, null).show();
        });
    }

    void customAssets(MusicCatalog.Song song) {
        String path = "/api/custom-assets/" + song.id();
        activity.request(owner -> api.get(owner, path), data -> {
            LinearLayout fields = ui.form();
            ui.add(fields, ui.button("上传封面", () -> activity.files.pick(new String[] { "image/*" }, selected -> {
                if (selected.isEmpty()) return;
                activity.request(owner -> {
                    var parts = new MultipartBody.Builder().setType(MultipartBody.FORM);
                    activity.files.attach(parts, "cover", selected.get(0), 10L * 1024 * 1024);
                    return api.upload(owner, path + "/cover", parts.build());
                }, updated -> activity.assetsChanged(song, updated));
            })), 0);
            if (data.optBoolean("has_custom_cover")) ui.add(fields, ui.textButton("恢复默认封面", () -> removeAsset(song, path, "cover", "恢复默认封面？")), 0);
            var lyrics = ui.field("LRC 歌词", NativeViews.MULTILINE, text(data, "custom_lyrics"));
            ui.add(fields, lyrics, 8);
            if (data.optBoolean("has_custom_lyrics")) ui.add(fields, ui.textButton("恢复默认歌词",
                    () -> removeAsset(song, path, "lyrics", "恢复默认歌词？")), 0);
            ui.formDialog("自定义封面和歌词", fields, "保存歌词", dialog -> {
                String value = NativeViews.value(lyrics).trim();
                if (value.isEmpty()) { lyrics.setError("请输入歌词内容"); return; }
                activity.submit(dialog, owner -> api.put(owner, path + "/lyrics", json("lyrics", value)), result -> activity.assetsChanged(song, result));
            });
        });
    }

    private void removeAsset(MusicCatalog.Song song, String path, String asset, String title) {
        ui.dialog(title).setPositiveButton("恢复", (dialog, index) -> activity.request(owner -> {
            api.delete(owner, path + "/" + asset);
            return api.get(owner, path);
        }, result -> activity.assetsChanged(song, result))).setNegativeButton(android.R.string.cancel, null).show();
    }

    private static String gib(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.2f GiB", bytes / 1073741824.0);
    }

    void cloudCache() {
        String path = "/api/admin/cloud-cache";
        activity.request(owner -> api.get(owner, path), data -> {
            boolean paused = data.optBoolean("paused");
            boolean online = data.optBoolean("online");
            String state = online ? (paused ? "已暂停" : "运行中") : "节点离线，播放自动回源";
            String message = state + "\n一起听下一首优先，空闲时缓存热门原音质歌曲"
                    + "\n\n缓存  " + data.optInt("cached") + " 首  ·  " + gib(data.optLong("used"))
                    + " / " + gib(data.optLong("limit"))
                    + "\n磁盘剩余  " + gib(data.optLong("free"))
                    + "\n待完成  " + data.optInt("queued") + " 首"
                    + (data.optInt("active") > 0 ? "  ·  正在传输" : "")
                    + "\n\n本次服务运行期间\n命中请求  " + data.optLong("hits")
                    + "  ·  未命中  " + data.optLong("misses")
                    + "\n预取流量  " + gib(data.optLong("pulled"))
                    + "  ·  异常  " + data.optInt("errors") + " 次";
            ui.dialog("云端音频缓存").setMessage(message)
                    .setPositiveButton("刷新", (d, i) -> cloudCache())
                    .setNeutralButton(paused ? "恢复缓存" : "暂停缓存", (d, i) ->
                            activity.request(owner -> api.post(owner, path + "?paused=" + !paused, json()),
                                    ignored -> cloudCache()))
                    .setNegativeButton("关闭", null).show();
        });
    }

    void users() {
        activity.request(owner -> api.list(owner, "/api/admin/users"), items -> {
            List<JSONObject> entries = objects(items);
            String[] labels = new String[entries.size()];
            boolean createAdmin = false;
            for (int i = 0; i < labels.length; i++) {
                JSONObject user = entries.get(i);
                createAdmin |= user.optBoolean("can_create_admin");
                labels[i] = text(user, "nickname") + "　" + text(user, "username")
                        + (user.optBoolean("is_banned") ? " · 已封禁" : "") + ("Admin".equals(text(user, "role")) ? " · 管理员" : "");
            }
            boolean allowAdmin = createAdmin;
            ui.dialog("用户管理").setItems(labels, (dialog, index) -> userActions(entries.get(index)))
                    .setPositiveButton("创建用户", (dialog, index) -> createUser(allowAdmin))
                    .setNegativeButton(android.R.string.cancel, null).show();
        });
    }

    private void userActions(JSONObject user) {
        List<String> choices = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (user.optBoolean("can_reset_password")) { choices.add("重置密码"); actions.add(() -> resetPassword(user)); }
        if (user.optBoolean("can_ban_user")) { choices.add("封禁用户"); actions.add(() -> ban(user)); }
        if (user.optBoolean("can_unban_user")) { choices.add("查看有效封禁"); actions.add(() -> userBans(user)); }
        if (user.optBoolean("can_delete_user")) { choices.add("删除用户"); actions.add(() -> deleteUser(user)); }
        var dialog = ui.dialog(text(user, "username")).setNegativeButton(android.R.string.cancel, null);
        if (choices.isEmpty()) dialog.setMessage(text(user, "password_display"));
        else dialog.setItems(choices.toArray(new String[0]), (window, index) -> actions.get(index).run());
        dialog.show();
    }

    private void createUser(boolean canCreateAdmin) {
        LinearLayout form = ui.form();
        var username = ui.field("用户名", InputType.TYPE_CLASS_TEXT, "");
        var pass = ui.field("初始密码", NativeViews.PASSWORD, "");
        var nickname = ui.field("昵称", InputType.TYPE_CLASS_TEXT, "");
        ui.add(form, username, 0);
        ui.add(form, pass, 8);
        ui.add(form, nickname, 8);
        Spinner role = spinner(canCreateAdmin ? new String[] { "普通用户", "管理员" } : new String[] { "普通用户" });
        ui.add(form, role, 8);
        ui.formDialog("创建用户", form, "创建", dialog -> {
            String name = NativeViews.value(username).trim();
            String password = NativeViews.value(pass);
            String alias = NativeViews.value(nickname).trim();
            if (name.isEmpty()) { username.setError("请输入用户名"); return; }
            if (password.length() < 4) { pass.setError("密码至少 4 个字符"); return; }
            String level = role.getSelectedItemPosition() == 1 ? "Admin" : "User";
            activity.submit(dialog, owner -> api.post(owner, "/api/admin/users", json("username", name,
                    "password", password, "nickname", alias.isEmpty() ? name : alias, "role", level)), result -> users());
        });
    }

    private void resetPassword(JSONObject user) {
        LinearLayout form = ui.form();
        var pass = ui.field("新密码", NativeViews.PASSWORD, "");
        ui.add(form, pass, 0);
        ui.formDialog("重置 " + text(user, "username") + " 的密码", form, "保存", dialog -> {
            String password = NativeViews.value(pass);
            if (password.length() < 4) { pass.setError("密码至少 4 个字符"); return; }
            activity.submit(dialog, owner -> api.put(owner, userPath(user) + "/password", json("new_password", password)),
                    result -> activity.notify("密码已重置"));
        });
    }

    private void ban(JSONObject user) {
        LinearLayout form = ui.form();
        var reason = ui.field("封禁原因", InputType.TYPE_CLASS_TEXT, "");
        var duration = ui.field("时长（小时，留空为永久）", InputType.TYPE_CLASS_NUMBER, "");
        ui.add(form, reason, 0);
        ui.add(form, duration, 8);
        ui.formDialog("封禁 " + text(user, "username"), form, "封禁", dialog -> {
            String explanation = NativeViews.value(reason).trim();
            String value = NativeViews.value(duration).trim();
            if (explanation.isEmpty()) { reason.setError("请输入封禁原因"); return; }
            int hours = 0;
            if (!value.isEmpty()) {
                try { hours = Integer.parseInt(value); }
                catch (NumberFormatException ignored) { }
                if (hours <= 0) { duration.setError("请输入有效的小时数"); return; }
            }
            JSONObject command = hours == 0 ? json("scope", "all", "reason", explanation, "permanent", true)
                    : json("scope", "all", "reason", explanation, "hours", hours);
            activity.submit(dialog, owner -> api.post(owner, userPath(user) + "/ban", command), result -> users());
        });
    }

    private void deleteUser(JSONObject user) {
        ui.dialog("删除用户？").setMessage(text(user, "username"))
                .setPositiveButton("删除", (dialog, index) -> activity.request(owner -> {
                    api.delete(owner, userPath(user));
                    return null;
                }, ignored -> users())).setNegativeButton(android.R.string.cancel, null).show();
    }

    void bans(boolean activeOnly) {
        activity.request(owner -> api.list(owner, "/api/admin/bans?limit=100&active_only=" + activeOnly), result -> {
            List<JSONObject> entries = objects(result);
            var dialog = ui.dialog("封禁记录").setNegativeButton(android.R.string.cancel, null)
                    .setNeutralButton(activeOnly ? "查看全部" : "只看生效中", (window, which) -> bans(!activeOnly));
            if (entries.isEmpty()) dialog.setMessage("暂无记录");
            else dialog.setItems(entries.stream().map(this::banLabel).toArray(String[]::new),
                    (window, index) -> banDetails(entries.get(index), () -> bans(activeOnly)));
            dialog.show();
        });
    }

    private void userBans(JSONObject user) {
        JSONArray records = user.optJSONArray("active_bans");
        if (records == null) return;
        List<JSONObject> entries = objects(records);
        ui.dialog("有效封禁").setItems(entries.stream().map(item -> text(item, "reason")).toArray(String[]::new),
                (dialog, index) -> revoke(entries.get(index).optLong("ban_id"), this::users))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private String banLabel(JSONObject record) {
        String subject = text(record, "target_username");
        if (subject.isEmpty()) subject = text(record, "subject_value");
        return subject + " · " + (record.optBoolean("is_active") ? "生效中" : "已结束");
    }

    private void banDetails(JSONObject record, Runnable refreshed) {
        String time = record.optBoolean("is_permanent") ? "永久" : text(record, "banned_until");
        var dialog = ui.dialog(banLabel(record)).setMessage(text(record, "reason") + "\n到期时间 " + time)
                .setNegativeButton(android.R.string.cancel, null);
        if (record.optBoolean("is_active")) dialog.setPositiveButton("解除封禁", (window, index) -> revoke(record.optLong("ban_id"), refreshed));
        dialog.show();
    }

    private void revoke(long id, Runnable refreshed) {
        LinearLayout form = ui.form();
        var reason = ui.field("解除原因", InputType.TYPE_CLASS_TEXT, "管理员解除");
        ui.add(form, reason, 0);
        ui.formDialog("解除封禁", form, "解除", dialog -> {
            String value = NativeViews.value(reason).trim();
            activity.submit(dialog, owner -> api.post(owner, "/api/admin/bans/" + id + "/revoke", json("reason", value)), result -> refreshed.run());
        });
    }

    private static String userPath(JSONObject user) { return "/api/admin/users/" + user.optLong("user_id"); }

    Spinner spinner(String[] options) { return spinner(activity, options); }

    static Spinner spinner(MainActivity activity, String[] options) {
        Spinner spinner = new Spinner(activity, Spinner.MODE_DROPDOWN);
        spinner.setPopupBackgroundDrawable(activity.ui.surface(R.color.music_surface_high, 12));
        spinner.setBackgroundTintList(android.content.res.ColorStateList.valueOf(activity.ui.color(R.color.music_outline)));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, options) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView label = (TextView) super.getView(position, recycled, parent);
                label.setTextColor(activity.ui.color(R.color.music_on_surface));
                return label;
            }

            @Override public View getDropDownView(int position, View recycled, ViewGroup parent) {
                TextView label = (TextView) super.getDropDownView(position, recycled, parent);
                label.setTextColor(activity.ui.color(R.color.music_on_surface));
                return label;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setMinimumHeight(activity.ui.dp(48));
        return spinner;
    }

    static List<JSONObject> objects(JSONArray entries) {
        List<JSONObject> result = new ArrayList<>();
        if (entries != null) for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item != null) result.add(item);
        }
        return result;
    }
}
