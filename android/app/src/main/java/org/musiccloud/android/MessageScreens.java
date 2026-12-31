package org.musiccloud.android;

import android.graphics.Typeface;
import android.net.Uri;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MultipartBody;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.MusicCloudApi.text;

final class MessageScreens {
    private static final long MAX_FILE_SIZE = 100L * 1024 * 1024;
    private static final Pattern INLINE = Pattern.compile("\\*\\*([^*]+)\\*\\*|`([^`]+)`|\\[([^]]+)]\\((https?://[^\\s)]+)\\)");
    private final MainActivity activity;
    private final NativeViews ui;
    private final MusicCloudApi api;

    MessageScreens(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
        api = activity.api;
    }

    void list(boolean announcement) {
        String path = announcement ? "/api/announcements" : "/api/tickets";
        activity.request(owner -> api.list(owner, path), result -> {
            List<JSONObject> items = AppPages.objects(result);
            String[] titles = new String[items.size()];
            for (int i = 0; i < titles.length; i++) {
                JSONObject item = items.get(i);
                String prefix = announcement && item.optBoolean("is_pinned") ? "置顶 · " : "";
                String suffix = announcement ? "" : " · " + text(item, "status_label");
                titles[i] = prefix + text(item, "title") + suffix;
            }
            var dialog = ui.dialog(announcement ? "公告" : "反馈工单").setNegativeButton("关闭", null)
                    .setNeutralButton("刷新", (window, index) -> list(announcement));
            if (titles.length == 0) dialog.setMessage(announcement ? "暂无公告" : "暂无工单");
            else dialog.setItems(titles, (window, index) -> {
                long id = items.get(index).optLong(announcement ? "announcement_id" : "ticket_id");
                detail(announcement, id);
            });
            if (announcement && activity.isAdmin()) {
                dialog.setPositiveButton("发布公告", (window, index) -> activity.request(owner -> api.list(owner, "/api/admin/users"),
                        users -> compose(true, 0, AppPages.objects(users))));
            } else if (!announcement) dialog.setPositiveButton("新建工单", (window, index) -> compose(false, 0, java.util.Collections.emptyList()));
            dialog.show();
        });
    }

    void showPending() {
        activity.request(owner -> api.list(owner, "/api/announcements?pending=true"), result -> {
            var pending = new java.util.ArrayDeque<Long>();
            for (JSONObject item : AppPages.objects(result)) {
                long id = item.optLong("announcement_id");
                if (id > 0 && item.optBoolean("show_on_startup")) pending.add(id);
            }
            showNext(pending);
        }, ignored -> { });
    }

    private String receipt(long id) {
        return "notice_read_" + activity.profile.optLong("UserID") + "_" + id;
    }

    private void markRead(long id) {
        String key = receipt(id);
        activity.prefs.edit().putBoolean(key, true).apply();
        activity.request(owner -> api.post(owner, "/api/announcements/" + id + "/read", json()),
                result -> activity.prefs.edit().remove(key).apply(), ignored -> { });
    }

    private void showNext(java.util.ArrayDeque<Long> pending) {
        while (!pending.isEmpty()) {
            long id = pending.remove();
            if (activity.prefs.getBoolean(receipt(id), false)) {
                markRead(id);
                continue;
            }
            detail(true, id, pending);
            break;
        }
    }

    private void detail(boolean announcement, long id) {
        detail(announcement, id, null);
    }

    private void detail(boolean announcement, long id, java.util.ArrayDeque<Long> pending) {
        String path = (announcement ? "/api/announcements/" : "/api/tickets/") + id;
        activity.request(owner -> api.get(owner, path), data -> {
            LinearLayout content = ui.form();
            var dialog = ui.dialog(text(data, "title")).setNegativeButton("返回", (window, index) -> list(announcement));
            if (announcement) {
                ui.add(content, ui.text(text(data, "sender_name") + " · " + text(data, "created_at"), 13, R.color.music_on_variant), 0);
                if (activity.isAdmin() && pending == null && !text(data, "target_label").isEmpty())
                    ui.add(content, ui.text("接收对象 · " + text(data, "target_label"), 13, R.color.music_on_variant), 4);
                body(content, data);
                if (pending != null) {
                    dialog.setNegativeButton(null, null);
                    dialog.setPositiveButton(pending.isEmpty() ? "知道了" : "下一条", null);
                } else if (activity.isAdmin()) {
                    dialog.setPositiveButton(data.optBoolean("is_pinned") ? "取消置顶" : "置顶", (window, index) ->
                            activity.request(owner -> api.put(owner, path + "/pin", json("is_pinned", !data.optBoolean("is_pinned"))),
                                    result -> detail(true, id)));
                    dialog.setNeutralButton("删除", (window, index) -> ui.dialog("删除公告？").setMessage(text(data, "title"))
                            .setPositiveButton("删除", (confirm, which) -> activity.request(owner -> {
                                api.delete(owner, path);
                                return null;
                            }, result -> list(true))).setNegativeButton(android.R.string.cancel, null).show());
                }
            } else {
                ui.add(content, ui.text(text(data, "status_label"), 14, R.color.music_primary), 0);
                for (JSONObject message : AppPages.objects(data.optJSONArray("messages"))) {
                    String result = text(message, "result_label");
                    String author = text(message, "author_name") + (result.isEmpty() ? "" : " · " + result);
                    ui.add(content, ui.title(author, 16), 16);
                    ui.add(content, ui.text(text(message, "created_at"), 12, R.color.music_on_variant), 2);
                    body(content, message);
                }
                String state = text(data, "status");
                if ("pending".equals(state) || "in_progress".equals(state)) dialog.setPositiveButton("回复", (window, index) ->
                        compose(false, id, java.util.Collections.emptyList()));
            }
            var session = api.activeAccount();
            var window = dialog.setView(ui.scroll(content)).show();
            if (announcement && data.optBoolean("show_on_startup")) {
                // A response can arrive while the app is in the background.
                var decor = window.getWindow().getDecorView();
                if (decor.hasWindowFocus()) markRead(id);
                else decor.getViewTreeObserver().addOnWindowFocusChangeListener(
                        new android.view.ViewTreeObserver.OnWindowFocusChangeListener() {
                    @Override public void onWindowFocusChanged(boolean focused) {
                        if (!focused) return;
                        decor.getViewTreeObserver().removeOnWindowFocusChangeListener(this);
                        if (api.activeAccount() == session && activity.profile != null) markRead(id);
                    }
                });
            }
            if (pending != null) window.setOnDismissListener(ignored -> {
                if (!activity.isFinishing() && !activity.isDestroyed() && activity.api.activeAccount() == session)
                    showNext(pending);
            });
        }, error -> {
            if (pending == null) activity.notify(error);
            else showNext(pending);
        });
    }

    private void body(LinearLayout content, JSONObject data) {
        String words = text(data, "body");
        if (!words.isEmpty()) {
            CharSequence display = "markdown".equals(text(data, "body_format")) ? markdown(words) : words;
            var message = ui.text(display, 16, R.color.music_on_surface);
            message.setMovementMethod(LinkMovementMethod.getInstance());
            ui.add(content, message, 8);
        }
        for (JSONObject file : AppPages.objects(data.optJSONArray("attachments"))) {
            ui.add(content, ui.textButton("保存附件 · " + text(file, "original_name"), () -> download(file)), 4);
        }
    }

    private void compose(boolean announcement, long ticketId, List<JSONObject> users) {
        boolean reply = ticketId > 0;
        LinearLayout content = ui.form();
        var title = ui.field("标题", InputType.TYPE_CLASS_TEXT, "");
        if (!reply) ui.add(content, title, 0);
        var body = ui.field(reply ? "回复内容" : "内容", NativeViews.MULTILINE, "");
        ui.add(content, body, 8);
        Spinner destination = null;
        CheckBox pin = new CheckBox(activity);
        ui.styleCompound(pin);
        CheckBox startup = new CheckBox(activity);
        List<JSONObject> regular = new ArrayList<>(), admins = new ArrayList<>();
        Spinner[] members = new Spinner[2];
        if (announcement) {
            for (JSONObject user : users) {
                if (user.optBoolean("is_active", true) && user.optLong("user_id") > 0)
                    ("Admin".equals(text(user, "role")) ? admins : regular).add(user);
            }
            destination = AppPages.spinner(activity, new String[] { "全体人员", "普通用户", "管理员" });
            destination.setContentDescription("接收对象");
            ui.add(content, destination, 8);
            for (int i = 0; i < members.length; i++) {
                var group = i == 0 ? regular : admins;
                String[] labels = new String[group.size() + 1];
                labels[0] = i == 0 ? "全部普通用户" : "全部管理员";
                for (int j = 0; j < group.size(); j++)
                    labels[j + 1] = text(group.get(j), "nickname") + " · " + text(group.get(j), "username");
                members[i] = AppPages.spinner(activity, labels);
                members[i].setContentDescription("选择组内成员");
                members[i].setVisibility(android.view.View.GONE);
                ui.add(content, members[i], 4);
            }
            destination.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
                @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int index, long id) {
                    for (int i = 0; i < members.length; i++) {
                        members[i].setVisibility(index == i + 1 ? android.view.View.VISIBLE : android.view.View.GONE);
                        if (index != i + 1) members[i].setSelection(0);
                    }
                }
            });
            pin.setText("置顶公告");
            ui.add(content, pin, 0);
            ui.styleCompound(startup);
            startup.setText("进入应用时弹出，已读后不再提醒");
            ui.add(content, startup, 0);
        } else if (reply && activity.isAdmin()) {
            destination = AppPages.spinner(activity, new String[] { "更新回复", "跟进中", "已处理", "拒绝" });
            destination.setContentDescription("工单处理结果");
            ui.add(content, destination, 8);
        }

        int limit = announcement ? 10 : 9;
        Set<Uri> attachments = new LinkedHashSet<>();
        LinearLayout chosen = ui.column();
        var attach = ui.textButton("添加附件", () -> activity.files.pick(announcement ? new String[] { "*/*" }
                : new String[] { "image/*", "audio/*", "video/*" }, files -> {
            for (Uri file : files) {
                if (attachments.size() >= limit) { activity.notify("最多添加 " + limit + " 个附件"); break; }
                if (!attachments.add(file)) continue;
                var remove = ui.textButton("移除 · " + activity.files.name(file), () -> { });
                remove.setOnClickListener(view -> { attachments.remove(file); chosen.removeView(view); });
                ui.add(chosen, remove, 0);
            }
        }));
        ui.add(content, attach, 6);
        ui.add(content, chosen, 0);
        Spinner choice = destination;
        ui.formDialog(announcement ? "发布公告" : reply ? "回复工单" : "新建工单", content,
                announcement ? "发布" : reply ? "回复" : "提交", dialog -> {
            String heading = NativeViews.value(title).trim();
            String message = NativeViews.value(body).trim();
            if (!reply && heading.isEmpty()) { title.setError("请输入标题"); return; }
            if (message.isEmpty() && attachments.isEmpty()) { body.setError("请填写内容或添加附件"); return; }
            int selected = choice == null ? 0 : choice.getSelectedItemPosition();
            boolean pinned = pin.isChecked();
            boolean popup = startup.isChecked();
            int member = announcement && selected > 0 ? members[selected - 1].getSelectedItemPosition() : 0;
            String recipient = member > 0 ? text((selected == 1 ? regular : admins).get(member - 1), "user_id") : "";
            List<Uri> files = new ArrayList<>(attachments);
            activity.submit(dialog, owner -> {
                MultipartBody.Builder parts = new MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("body", message).addFormDataPart("body_format", "markdown");
                if (!reply) parts.addFormDataPart("title", heading);
                if (announcement) {
                    if (member > 0) parts.addFormDataPart("target_user_id", recipient);
                    else if (selected > 0) parts.addFormDataPart("target_role", selected == 1 ? "User" : "Admin");
                    parts.addFormDataPart("show_on_startup", Boolean.toString(popup));
                    parts.addFormDataPart("is_pinned", Boolean.toString(pinned));
                } else if (reply && selected > 0) {
                    parts.addFormDataPart("result", new String[] { "", "following", "processed", "rejected" }[selected]);
                }
                for (Uri file : files) activity.files.attach(parts, "attachments", file, MAX_FILE_SIZE);
                String path = announcement ? "/api/announcements/targeted" : reply ? "/api/tickets/" + ticketId + "/messages" : "/api/tickets";
                return api.upload(owner, path, parts.build());
            }, result -> {
                long created = result.optLong(announcement ? "announcement_id" : "ticket_id", ticketId);
                if (created > 0) detail(announcement, created);
                else list(announcement);
            });
        });
    }

    private void download(JSONObject attachment) {
        if (attachment.optLong("file_size") > MAX_FILE_SIZE) { activity.notify("附件过大，无法保存。"); return; }
        String path = text(attachment, "url");
        String name = text(attachment, "original_name");
        activity.saveAttachment(owner -> api.download(owner, path), name, MAX_FILE_SIZE);
    }

    static CharSequence markdown(String input) {
        SpannableStringBuilder result = new SpannableStringBuilder();
        for (String original : input.split("\\r?\\n", -1)) {
            if (result.length() > 0) result.append('\n');
            String line = original;
            int heading = 0;
            while (heading < line.length() && heading < 6 && line.charAt(heading) == '#') heading++;
            boolean isHeading = heading > 0 && heading < line.length() && line.charAt(heading) == ' ';
            if (isHeading) line = line.substring(heading + 1);
            else if (line.startsWith("- ") || line.startsWith("* ")) line = "• " + line.substring(2);
            int lineStart = result.length();
            Matcher matches = INLINE.matcher(line);
            int end = 0;
            while (matches.find()) {
                result.append(line, end, matches.start());
                int start = result.length();
                if (matches.group(1) != null) {
                    result.append(matches.group(1));
                    result.setSpan(new StyleSpan(Typeface.BOLD), start, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (matches.group(2) != null) {
                    result.append(matches.group(2));
                    result.setSpan(new TypefaceSpan("monospace"), start, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else {
                    result.append(matches.group(3));
                    result.setSpan(new URLSpan(matches.group(4)), start, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                end = matches.end();
            }
            result.append(line, end, line.length());
            if (isHeading && lineStart < result.length()) {
                result.setSpan(new RelativeSizeSpan(heading == 1 ? 1.35f : 1.15f), lineStart, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                result.setSpan(new StyleSpan(Typeface.BOLD), lineStart, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return result;
    }
}
