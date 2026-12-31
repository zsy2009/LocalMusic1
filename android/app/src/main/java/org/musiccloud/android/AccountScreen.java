package org.musiccloud.android;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.materialswitch.MaterialSwitch;

import org.json.JSONObject;

import okhttp3.MultipartBody;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.MusicCloudApi.text;
import static org.musiccloud.android.NativeViews.WRAP;

final class AccountScreen {
    private final MainActivity activity;
    private final NativeViews ui;
    private final MusicCloudApi api;
    final ScrollView view;
    private final TextView name;
    private final TextView username;
    private final ImageView avatar;
    private final TextView preferred;
    private final TextView preloadNextRow;
    private final TextView adaptiveQualityRow;
    private final TextView mediaControlRow;
    private AlertDialog qualityDialog;
    private CharSequence[] qualityLabels;
    private final MaterialSwitch visualizer;
    private final TextView motionSummary;
    private final TextView coverLocation;
    private final TextView weather;
    private final TextView ip;
    private boolean updating;
    private int infoRequest;
    private TextView ipDetails;
    private boolean queryingIp;

    AccountScreen(MainActivity activity, AppPages pages) {
        this.activity = activity;
        ui = activity.ui;
        api = activity.api;
        LinearLayout panel = ui.column();
        panel.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(22));
        view = ui.scroll(panel);
        ui.add(panel, ui.title("我的", 30), 0);

        LinearLayout account = ui.row();
        account.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        account.setBackground(ui.surface(R.color.music_primary_container, 22));
        avatar = ui.cover(24);
        account.addView(avatar, new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)));
        LinearLayout labels = ui.column();
        labels.setPaddingRelative(ui.dp(12), 0, 0, 0);
        name = ui.title("", 19);
        username = ui.text("", 14, R.color.music_on_variant);
        labels.addView(name);
        labels.addView(username);
        account.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        account.addView(ui.text("个人资料 ›", 14, R.color.music_on_primary_container));
        ui.clickable(account, this::profile);
        ui.add(panel, account, 12);

        LinearLayout playback = section(panel, "播放设置");
        preferred = row(playback, "默认音质", "", this::chooseQuality);
        adaptiveQualityRow = row(playback, "音质适应策略", adaptivePolicyLabel(), this::chooseAdaptivePolicy);
        preloadNextRow = row(playback, "提前加载下一首", preloadModeLabel(), this::choosePreloadMode);
        visualizer = switchRow(playback, activity.getString(R.string.rhythm_bar));
        switchSummary(playback, R.string.rhythm_bar_detail);
        visualizer.setOnCheckedChangeListener((button, enabled) -> {
            if (!updating) activity.changeVisualizer(enabled);
        });
        row(playback, "听歌统计", "", pages::stats);

        LinearLayout audioSection = section(panel, "音频与设备");
        MaterialSwitch pauseNoisy = switchRow(audioSection, "拔出耳机时暂停");
        pauseNoisy.setChecked(activity.prefs.getBoolean("audio_pause_noisy", true));
        pauseNoisy.setOnCheckedChangeListener((b, on) -> activity.prefs.edit().putBoolean("audio_pause_noisy", on).apply());
        MaterialSwitch resumeReconnect = switchRow(audioSection, "重新连接耳机后恢复播放");
        resumeReconnect.setChecked(activity.prefs.getBoolean("audio_resume_reconnect", false));
        resumeReconnect.setOnCheckedChangeListener((b, on) -> activity.prefs.edit().putBoolean("audio_resume_reconnect", on).apply());
        MaterialSwitch resumeInterrupt = switchRow(audioSection, "临时音频中断结束后恢复");
        resumeInterrupt.setChecked(activity.prefs.getBoolean("audio_resume_interruption", true));
        resumeInterrupt.setOnCheckedChangeListener((b, on) -> activity.prefs.edit().putBoolean("audio_resume_interruption", on).apply());
        mediaControlRow = row(audioSection, "一起听时系统媒体控制", mediaControlLabel(), this::chooseMediaControl);

        LinearLayout preferences = section(panel, "应用设置");
        row(preferences, "主题颜色", "", this::chooseTheme);
        MaterialSwitch motion = switchRow(preferences, activity.getString(R.string.interface_motion));
        motionSummary = switchSummary(preferences, R.string.interface_motion_detail);
        motion.setChecked(activity.motionRequested());
        motion.setOnCheckedChangeListener((button, checked) -> {
            activity.setMotionRequested(checked);
            refreshMotionSummary();
        });
        refreshMotionSummary();
        coverLocation = row(preferences, "封面缓存", activity.coverSettings.location(), activity.coverSettings::open);
        row(preferences, "下载管理", "歌曲下载进度、记录与保存目录", activity.downloads::open);
        row(preferences, activity.getString(R.string.update_channel), BuildConfig.VERSION_NAME + BuildConfig.RELEASE_SUFFIX, activity::openAppUpdates);
        weather = row(preferences, "天气地区", "", () -> new RegionPicker(activity).show());
        ip = row(preferences, "公网 IP", "", this::showIpDetails);

        LinearLayout help = section(panel, "帮助与反馈");
        row(help, "公告", "", () -> pages.messages.list(true));
        row(help, "反馈工单", "", () -> pages.messages.list(false));
        if (activity.isAdmin()) {
            LinearLayout manage = section(panel, "管理");
            row(manage, "用户管理", "", pages::users);
            row(manage, "云端音频缓存", "一起听 · 热门歌曲", pages::cloudCache);
            row(manage, "封禁记录", "", () -> pages.bans(true));
            row(manage, "同步曲库", "", () -> ui.dialog("同步曲库").setMessage("开始扫描服务器上的音乐文件？")
                    .setPositiveButton("开始", (dialog, which) -> activity.syncLibrary())
                    .setNegativeButton(android.R.string.cancel, null).show());
        }

        ui.add(panel, ui.textButton("退出登录", () -> ui.dialog("退出登录？")
                .setPositiveButton("退出", (dialog, which) -> activity.signOut())
                .setNegativeButton(android.R.string.cancel, null).show()), 16);
        ui.add(panel, ui.textButton(activity.getString(R.string.exit_app), () ->
                ui.dialog(activity.getString(R.string.exit_app_prompt))
                        .setMessage(R.string.exit_app_message)
                        .setPositiveButton(R.string.exit_app, (dialog, which) -> activity.exitApplication())
                        .setNegativeButton(android.R.string.cancel, null).show()), 4);
        update();
    }

    private LinearLayout section(LinearLayout panel, String label) {
        ui.add(panel, ui.title(label, 16), 18);
        LinearLayout group = ui.column();
        group.setBackground(ui.surface(R.color.music_surface_low, 20));
        ui.add(panel, group, 6);
        return group;
    }

    void refreshCacheLocation() { detail(coverLocation, activity.coverSettings.location()); }

    private TextView row(LinearLayout group, String title, String subtitle, Runnable action) {
        LinearLayout line = ui.row();
        line.setMinimumHeight(ui.dp(54));
        line.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        LinearLayout labels = ui.column();
        labels.addView(ui.text(title, 16, R.color.music_on_surface));
        TextView detail = ui.text(subtitle, 13, R.color.music_on_variant);
        detail.setVisibility(subtitle.isEmpty() ? TextView.GONE : TextView.VISIBLE);
        labels.addView(detail);
        line.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        line.addView(ui.text("›", 22, R.color.music_on_variant));
        ui.clickable(line, action);
        group.addView(line);
        return detail;
    }

    private MaterialSwitch switchRow(LinearLayout group, String title) {
        MaterialSwitch setting = new MaterialSwitch(activity);
        setting.setText(title);
        setting.setTextColor(ui.color(R.color.music_on_surface));
        setting.setTextSize(16);
        setting.setGravity(Gravity.CENTER_VERTICAL);
        setting.setMinHeight(ui.dp(48));
        setting.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        setting.setTrackTintList(new ColorStateList(new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                new int[] { ui.color(R.color.music_primary), ui.color(R.color.music_surface_high) }));
        setting.setThumbTintList(new ColorStateList(new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                new int[] { ui.color(R.color.music_on_primary), ui.color(R.color.music_on_variant) }));
        ui.tintRipple(setting.getBackground());
        ui.add(group, setting, 0);
        return setting;
    }

    private TextView switchSummary(LinearLayout group, int description) {
        TextView summary = ui.text(activity.getText(description), 13, R.color.music_on_variant);
        summary.setPaddingRelative(ui.dp(14), 0, ui.dp(14), ui.dp(10));
        ui.add(group, summary, 0);
        return summary;
    }

    void refreshMotionSummary() {
        motionSummary.setText(activity.motionRequested() && !ValueAnimator.areAnimatorsEnabled()
                ? R.string.interface_motion_limited : R.string.interface_motion_detail);
    }

    void update() {
        JSONObject profile = activity.profile;
        name.setText(text(profile, "Nickname"));
        username.setText(text(profile, "Username"));
        activity.covers.show(avatar, text(profile, "AvatarUrl"), R.drawable.ic_person);
        refreshPlaybackPreferences();
        detail(weather, WeatherRegion.profilePath(profile));
    }

    void refreshPlaybackPreferences() {
        refreshQuality();
        detail(adaptiveQualityRow, adaptivePolicyLabel());
        detail(preloadNextRow, preloadModeLabel());
        detail(mediaControlRow, mediaControlLabel());
    }

    void visualizerPreference(boolean enabled, boolean saving) {
        updating = true;
        visualizer.setChecked(enabled);
        visualizer.setEnabled(!saving);
        updating = false;
    }

    private static void detail(TextView view, String value) {
        view.setText(value);
        view.setVisibility(value.isEmpty() ? TextView.GONE : TextView.VISIBLE);
    }

    private void profile() {
        ui.dialog("个人资料").setItems(activity.isAdmin() ? new String[] { "修改昵称", "更换头像" }
                : new String[] { "修改昵称", "更换头像", "修改密码" }, (dialog, index) -> {
            if (index == 0) rename();
            else if (index == 1) uploadAvatar();
            else changePassword();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void rename() {
        LinearLayout fields = ui.form();
        var nickname = ui.field("昵称", InputType.TYPE_CLASS_TEXT, text(activity.profile, "Nickname"));
        ui.add(fields, nickname, 0);
        ui.formDialog("修改昵称", fields, "保存", dialog -> {
            String value = NativeViews.value(nickname).trim();
            if (value.isEmpty()) { nickname.setError("请输入昵称"); return; }
            activity.submit(dialog, owner -> api.put(owner, "/api/users/me/profile", json("nickname", value)), result -> activity.refreshProfile());
        });
    }

    private void uploadAvatar() {
        activity.files.pick(new String[] { "image/jpeg", "image/png", "image/webp" }, files -> {
            if (files.isEmpty()) return;
            Uri avatar = files.get(0);
            activity.request(owner -> {
                var body = new MultipartBody.Builder().setType(MultipartBody.FORM);
                activity.files.attach(body, "avatar", avatar, 5L * 1024 * 1024);
                return api.upload(owner, "/api/users/me/avatar", body.build());
            }, result -> activity.refreshProfile());
        });
    }

    private void changePassword() {
        LinearLayout fields = ui.form();
        var previous = ui.field("原密码", NativeViews.PASSWORD, "");
        var next = ui.field("新密码", NativeViews.PASSWORD, "");
        var confirm = ui.field("确认新密码", NativeViews.PASSWORD, "");
        ui.add(fields, previous, 0);
        ui.add(fields, next, 8);
        ui.add(fields, confirm, 8);
        ui.formDialog("修改密码", fields, "保存", dialog -> {
            String oldPassword = NativeViews.value(previous);
            String newPassword = NativeViews.value(next);
            if (oldPassword.isEmpty()) { previous.setError("请输入原密码"); return; }
            if (newPassword.length() < 4) { next.setError("密码至少 4 个字符"); return; }
            if (!newPassword.equals(NativeViews.value(confirm))) { confirm.setError("两次密码输入不一致"); return; }
            activity.submit(dialog, owner -> api.put(owner, "/api/users/me/password",
                    json("old_password", oldPassword, "new_password", newPassword)), result -> activity.notify("密码已更新"));
        });
    }

    void refreshQuality() {
        detail(preferred, activity.audioQuality().label(activity.preferredQuality()));
        if (qualityDialog != null) {
            qualityLabels[0] = activity.audioQuality().label("original");
            qualityDialog.getListView().invalidateViews();
        }
    }

    private void chooseQuality() {
        activity.loadAudioQuality(false);
        int selected = AudioQuality.KEYS.indexOf(activity.preferredQuality());
        qualityLabels = activity.audioQuality().labels(AudioQuality.KEYS);
        qualityDialog = ui.dialog("默认音质").setSingleChoiceItems(qualityLabels, selected, (dialog, index) -> {
            activity.setPreferredQuality(AudioQuality.KEYS.get(index));
            detail(preferred, qualityLabels[index].toString());
            dialog.dismiss();
        }).setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(dialog -> qualityDialog = null).show();
    }

    private String preloadModeLabel() {
        return switch (activity.prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART)) {
            case PlaybackPreloadCache.MODE_OFF -> "关闭";
            case PlaybackPreloadCache.MODE_WIFI_ONLY -> "仅 Wi-Fi";
            default -> "智能预加载（推荐）";
        };
    }

    private void choosePreloadMode() {
        String[] keys = { PlaybackPreloadCache.MODE_OFF, PlaybackPreloadCache.MODE_SMART, PlaybackPreloadCache.MODE_WIFI_ONLY };
        String[] labels = { "关闭", "智能预加载（推荐）", "仅 Wi-Fi" };
        String saved = activity.prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART);
        int selected = Math.max(0, java.util.Arrays.asList(keys).indexOf(saved));
        ui.dialog("提前加载下一首").setSingleChoiceItems(labels, selected, (d, i) -> {
            activity.prefs.edit().putString("preload_next_mode", keys[i]).apply();
            detail(preloadNextRow, labels[i]);
            d.dismiss();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private String adaptivePolicyLabel() {
        return switch (activity.prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE)) {
            case AdaptiveQualityController.POLICY_SMOOTH -> "优先流畅";
            case AdaptiveQualityController.POLICY_LOCKED -> "始终使用首选音质";
            default -> "智能适应网络（推荐）";
        };
    }

    private void chooseAdaptivePolicy() {
        String[] keys = { AdaptiveQualityController.POLICY_ADAPTIVE, AdaptiveQualityController.POLICY_SMOOTH, AdaptiveQualityController.POLICY_LOCKED };
        String[] labels = { "智能适应网络（推荐）", "优先流畅", "始终使用首选音质" };
        String saved = activity.prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);
        int selected = Math.max(0, java.util.Arrays.asList(keys).indexOf(saved));
        ui.dialog("音质适应策略").setSingleChoiceItems(labels, selected, (d, i) -> {
            activity.prefs.edit().putString("adaptive_quality_policy", keys[i]).apply();
            detail(adaptiveQualityRow, labels[i]);
            d.dismiss();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private String mediaControlLabel() {
        return "room".equals(activity.prefs.getString("together_media_control", "local"))
                ? "按房间权限控制播放" : "仅控制本机（推荐）";
    }

    private void chooseMediaControl() {
        String[] keys = { "local", "room" };
        String[] labels = { "仅控制本机（推荐）", "按房间权限控制播放" };
        String saved = activity.prefs.getString("together_media_control", "local");
        int selected = "room".equals(saved) ? 1 : 0;
        ui.dialog("一起听时系统媒体控制").setSingleChoiceItems(labels, selected, (d, i) -> {
            activity.prefs.edit().putString("together_media_control", keys[i]).apply();
            detail(mediaControlRow, labels[i]);
            d.dismiss();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void chooseTheme() {
        String[] colors = { ThemeColors.SYSTEM, "default", "#3c6cb4", "#8457a8", "#b54f64", "#b6773a", "#277f7b" };
        String[] labels = { "跟随系统", "默认绿色", "蓝色", "紫色", "玫红色", "橙色", "青色", "自定义颜色" };
        String saved = activity.prefs.getString("theme", ThemeColors.SYSTEM);
        int checked = java.util.Arrays.asList(colors).indexOf(saved);
        ui.dialog("主题颜色").setSingleChoiceItems(labels, checked < 0 ? colors.length : checked, (dialog, selected) -> {
            dialog.dismiss();
            if (selected < colors.length) applyTheme(colors[selected]);
            else customTheme(saved);
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void customTheme(String previous) {
        LinearLayout form = ui.form();
        var code = ui.field("颜色值（例如 #2B6547）", InputType.TYPE_CLASS_TEXT, previous.startsWith("#") ? previous : "#2B6547");
        ui.add(form, code, 0);
        ui.formDialog("自定义主题颜色", form, "应用", dialog -> {
            String value = NativeViews.value(code).trim();
            if (!value.matches("#[a-fA-F0-9]{6}")) { code.setError("请输入 #RRGGBB 格式的颜色"); return; }
            dialog.dismiss();
            applyTheme(value);
        });
    }

    private void applyTheme(String color) {
        activity.prefs.edit().putString("theme", color).apply();
        activity.recreate();
    }

    private void showIpDetails() {
        var content = ui.form();
        ipDetails = ui.text("", 15, R.color.music_on_surface);
        ipDetails.setTextIsSelectable(true);
        ui.add(content, ipDetails, 0);
        var dialog = ui.dialog("公网 IP 详情").setView(ui.scroll(content))
                .setNegativeButton("关闭", null).setPositiveButton("刷新", null).show();
        dialog.setOnDismissListener(ignored -> ipDetails = null);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> refreshIp(true));
        refreshIp(false);
    }

    private void displayIp(PublicIpLookup.Result result) {
        detail(ip, result.summary());
        if (ipDetails != null) ipDetails.setText(result.details());
    }

    private void refreshIp(boolean manual) {
        var cached = PublicIpLookup.cached(activity.prefs);
        long wait = cached.remaining(System.currentTimeMillis());
        if (wait > 0) {
            displayIp(cached);
            if (manual) activity.notify("请在 " + ((wait + 59999) / 60000) + " 分钟后刷新");
            return;
        }
        detail(ip, "正在查询公网地址…");
        if (ipDetails != null) ipDetails.setText("正在查询 IPv4 和 IPv6…");
        if (queryingIp) return;
        queryingIp = true;
        activity.request(owner -> PublicIpLookup.current(activity.prefs, api, owner), result -> {
            queryingIp = false;
            displayIp(result);
        }, message -> {
            queryingIp = false;
            detail(ip, "查询失败，点击重试");
            if (ipDetails != null) ipDetails.setText(message);
        });
    }

    void refreshNetworkInfo() {
        int request = ++infoRequest;
        JSONObject profile = activity.profile;
        String name = WeatherRegion.profilePath(profile);
        refreshIp(false);
        String path = WeatherRegion.weatherPath(profile);
        if (path.isEmpty()) return;
        activity.request(owner -> api.get(owner, path), result -> {
            if (request != infoRequest) return;
            JSONObject data = result.optJSONObject("data");
            if (data == null) data = result;
            String condition = text(data, "weather");
            if (condition.isEmpty()) condition = text(data, "type");
            String temp = text(data, "temp");
            if (temp.isEmpty()) temp = text(data, "temperature");
            detail(weather, name + (condition.isEmpty() ? "" : " · " + condition) + (temp.isEmpty() ? "" : " · " + temp + " ℃"));
        }, message -> { if (request == infoRequest) detail(weather, name); });
    }

}
