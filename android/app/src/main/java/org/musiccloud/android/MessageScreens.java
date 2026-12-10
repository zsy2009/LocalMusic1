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

    private void detail(boolean announcement, long id) {
        String path = (announcement ? "/api/announcements/" : "/api/tickets/") + id;
        activity.request(owner -> api.get(owner, path), data -> {
            LinearLayout content = ui.form();
            var dialog = ui.dialog(text(data, "title")).setNegativeButton("返回", (window, index) -> list(announcement));
            if (announcement) {
                ui.add(content, ui.text(text(data, "sender_name") + " · " + text(data, "created_at"), 13, R.color.music_on_variant), 0);
                body(content, data);
                if (activity.isAdmin()) {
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
            dialog.setView(ui.scroll(content)).show();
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
        pin.setTextColor(ui.color(R.color.music_on_surface));
        pin.setButtonTintList(ui.selectionColors());
        if (announcement) {
            String[] targets = new String[users.size() + 1];
            targets[0] = "全体成员";
            for (int i = 0; i < users.size(); i++) targets[i + 1] = text(users.get(i), "nickname") + " · " + text(users.get(i), "username");
            destination = AppPages.spinner(activity, targets);
            destination.setContentDescription("接收对象");
            ui.add(content, destination, 8);
            pin.setText("置顶公告");
            ui.add(content, pin, 0);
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
            List<Uri> files = new ArrayList<>(attachments);
            activity.submit(dialog, owner -> {
                MultipartBody.Builder parts = new MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("body", message).addFormDataPart("body_format", "markdown");
                if (!reply) parts.addFormDataPart("title", heading);
                if (announcement) {
                    if (selected > 0) parts.addFormDataPart("target_user_id", text(users.get(selected - 1), "user_id"));
                    parts.addFormDataPart("is_pinned", Boolean.toString(pinned));
                } else if (reply && selected > 0) {
                    parts.addFormDataPart("result", new String[] { "", "following", "processed", "rejected" }[selected]);
                }
                for (Uri file : files) activity.files.attach(parts, "attachments", file, MAX_FILE_SIZE);
                String path = announcement ? "/api/announcements" : reply ? "/api/tickets/" + ticketId + "/messages" : "/api/tickets";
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
        activity.saveFile(owner -> api.download(owner, path), name, false, MAX_FILE_SIZE);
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
