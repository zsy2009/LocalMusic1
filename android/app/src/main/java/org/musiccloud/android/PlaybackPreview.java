package org.musiccloud.android;

import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

/** Two independent touch targets. Updating a message never moves the transport controls. */
final class PlaybackPreview extends LinearLayout {
    private final NativeViews ui;
    final LinearLayout queue, chat;
    final TextView track, message, badge;
    private final TextView label, chatLabel;
    private final LinearLayout queueHeader, chatHeader;
    private final View divider;

    PlaybackPreview(NativeViews ui, Runnable openQueue, Runnable openChat) {
        super(ui.context);
        this.ui = ui;
        setOrientation(VERTICAL);
        setBackground(ui.surface(R.color.music_surface, 16));
        setClipToOutline(true);
        queue = row(openQueue);
        queueHeader = header(queue, R.drawable.ic_queue);
        label = ui.text("下一首", 12, R.color.music_primary);
        NativeViews.truncate(label, 1);
        label.setPadding(0, 0, ui.dp(8), 0);
        queueHeader.addView(label, new LayoutParams(WRAP, WRAP));
        track = line(queue);
        end(queue);

        divider = new View(ui.context);
        divider.setBackgroundColor(ui.color(R.color.music_surface_high));
        LayoutParams rule = new LayoutParams(FILL, Math.max(1, ui.dp(.7f)));
        rule.setMarginStart(ui.dp(42));
        rule.setMarginEnd(ui.dp(14));
        addView(divider, rule);

        chat = row(openChat);
        chatHeader = header(chat, R.drawable.ic_room_chat);
        chatLabel = ui.text("聊天", 12, R.color.music_primary);
        NativeViews.truncate(chatLabel, 1);
        chatHeader.addView(chatLabel, new LayoutParams(0, WRAP, 1));
        chatLabel.setVisibility(GONE);
        message = line(chat);
        badge = ui.text("", 12, R.color.music_on_primary);
        badge.setGravity(Gravity.CENTER);
        badge.setMinWidth(ui.dp(22));
        badge.setMinHeight(ui.dp(22));
        badge.setPadding(ui.dp(6), 0, ui.dp(6), 0);
        badge.setBackground(ui.surface(R.color.music_primary, 16));
        chat.addView(badge, new LayoutParams(WRAP, WRAP));
        end(chat);
        setVisibility(GONE);
    }

    private LinearLayout row(Runnable click) {
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(48));
        row.setPaddingRelative(ui.dp(12), ui.dp(4), ui.dp(10), ui.dp(4));
        ui.clickable(row, click);
        addView(row, new LayoutParams(FILL, WRAP));
        return row;
    }

    private LinearLayout header(LinearLayout row, int resource) {
        LinearLayout header = ui.row();
        header.setBaselineAligned(false);
        LayoutParams params = new LayoutParams(ui.dp(20), ui.dp(20));
        params.setMarginEnd(ui.dp(10));
        header.addView(icon(resource, R.color.music_primary), params);
        row.addView(header, new LayoutParams(WRAP, WRAP));
        return header;
    }

    private ImageView icon(int resource, int color) {
        ImageView image = new ImageView(ui.context);
        image.setImageResource(resource);
        image.setImageTintList(ColorStateList.valueOf(ui.color(color)));
        return image;
    }

    private TextView line(LinearLayout row) {
        TextView text = ui.text("", 14, R.color.music_on_surface);
        NativeViews.truncate(text, 1);
        text.setMinHeight(Math.max(ui.dp(24), text.getLineHeight() + ui.dp(4)));
        text.setGravity(Gravity.CENTER_VERTICAL);
        text.setTextDirection(TEXT_DIRECTION_FIRST_STRONG);
        text.setPaddingRelative(0, 0, ui.dp(6), 0);
        row.addView(text, new LayoutParams(0, WRAP, 1));
        return text;
    }

    private void end(LinearLayout row) {
        LayoutParams arrow = new LayoutParams(ui.dp(16), ui.dp(16));
        arrow.setMarginStart(ui.dp(4));
        row.addView(icon(R.drawable.ic_preview_more, R.color.music_on_variant), arrow);
    }

    // Short landscape windows need both shortcuts and the entire transport above the fold.
    void compact(boolean compact) {
        if ((getOrientation() == HORIZONTAL) == compact) return;
        setOrientation(compact ? HORIZONTAL : VERTICAL);
        chatLabel.setVisibility(compact ? VISIBLE : GONE);
        ((LinearLayout) badge.getParent()).removeView(badge);
        if (compact) chatHeader.addView(badge);
        else chat.addView(badge, 2);
        for (LinearLayout row : new LinearLayout[]{queue, chat}) {
            row.setOrientation(compact ? VERTICAL : HORIZONTAL);
            row.setLayoutParams(new LayoutParams(compact ? 0 : FILL, WRAP, compact ? 1 : 0));
            LinearLayout header = row == queue ? queueHeader : chatHeader;
            header.setLayoutParams(new LayoutParams(compact ? FILL : WRAP, WRAP));
            header.setMinimumHeight(compact ? Math.max(ui.dp(24), badge.getLineHeight() + ui.dp(4)) : 0);
            TextView text = row == queue ? track : message;
            text.setLayoutParams(new LayoutParams(compact ? FILL : 0, WRAP, compact ? 0 : 1));
            row.getChildAt(row.getChildCount() - 1).setVisibility(compact ? GONE : VISIBLE);
        }
        int stroke = Math.max(1, ui.dp(.7f));
        LayoutParams rule = new LayoutParams(compact ? stroke : FILL, compact ? ui.dp(32) : stroke);
        rule.gravity = Gravity.CENTER_VERTICAL;
        if (!compact) {
            rule.setMarginStart(ui.dp(42));
            rule.setMarginEnd(ui.dp(14));
        }
        divider.setLayoutParams(rule);
    }

    void render(String next, boolean repeat, String latest, int unread) {
        setVisibility(next == null && latest == null ? GONE : VISIBLE);
        queue.setVisibility(next == null ? GONE : VISIBLE);
        chat.setVisibility(latest == null ? GONE : VISIBLE);
        divider.setVisibility(next != null && latest != null ? VISIBLE : GONE);
        String prefix = repeat ? "再听一次" : "下一首";
        set(label, prefix);
        set(track, next == null ? "" : next);
        queue.setContentDescription(next == null ? null : prefix + "，" + next + "，查看队列");
        String snippet = latest == null ? "" : latest.isEmpty() ? "房间聊天 · 说点什么吧" : latest;
        set(message, snippet);
        message.setTextColor(ui.color(latest != null && !latest.isEmpty()
                ? R.color.music_on_surface : R.color.music_on_variant));
        badge.setVisibility(unread > 0 && latest != null ? VISIBLE : GONE);
        set(badge, unread > 0 && latest != null ? String.valueOf(unread) : "");
        chat.setContentDescription(latest == null ? null : "打开房间聊天，"
                + (unread > 0 ? unread + " 条未读，" : "") + snippet);
    }

    private static void set(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }
}
