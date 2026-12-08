package org.musiccloud.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.shape.MaterialShapeDrawable;
import com.google.android.material.shape.ShapeAppearanceModel;

import java.util.function.BooleanSupplier;
import java.util.function.IntUnaryOperator;

final class ConnectionScreens {
    private final Context context;
    private final BooleanSupplier motionEnabled;
    private final IntUnaryOperator colors;

    ConnectionScreens(Context context, BooleanSupplier motionEnabled, IntUnaryOperator colors) {
        this.context = context;
        this.motionEnabled = motionEnabled;
        this.colors = colors;
    }

    View loading(boolean reconnecting) {
        FrameLayout cover = new FrameLayout(context);
        cover.setBackgroundColor(color(R.color.music_surface));
        cover.setClickable(true);
        LinearLayout content = column();
        TextView message = text(reconnecting ? "正在重新连接…" : "正在打开 MusicCloud…", 16, R.color.music_on_surface);
        message.setGravity(Gravity.CENTER);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, message, 0);

        LinearProgressIndicator progress = new LinearProgressIndicator(context);
        progress.setIndeterminate(true);
        progress.setIndicatorColor(color(R.color.music_primary));
        progress.setTrackColor(color(R.color.music_secondary_container));
        add(content, progress, 16);
        cover.addView(content, new FrameLayout.LayoutParams(dp(220), -2, Gravity.CENTER));
        return cover;
    }

    View unavailable(String message, Runnable retry) {
        ScrollView page = new ScrollView(context);
        page.setFillViewport(true);
        page.setBackgroundColor(color(R.color.music_surface));
        ViewCompat.setAccessibilityPaneTitle(page, "MusicCloud");
        FrameLayout frame = new FrameLayout(context);
        frame.setPadding(dp(24), dp(24), dp(24), dp(24));
        page.addView(frame, new ScrollView.LayoutParams(-1, -2));

        LinearLayout content = column();
        frame.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        ImageView note = new ImageView(context);
        note.setImageResource(R.drawable.ic_music_note);
        note.setImageTintList(ColorStateList.valueOf(color(R.color.music_on_primary_container)));
        MaterialShapeDrawable tile = new MaterialShapeDrawable(
                ShapeAppearanceModel.builder().setAllCornerSizes(dp(18)).build());
        tile.setFillColor(ColorStateList.valueOf(color(R.color.music_primary_container)));
        note.setBackground(tile);
        note.setPadding(dp(14), dp(14), dp(14), dp(14));
        note.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content.addView(note, new LinearLayout.LayoutParams(dp(52), dp(52)));

        TextView title = text("打不开 MusicCloud", 26, R.color.music_on_surface);
        ViewCompat.setAccessibilityHeading(title, true);
        add(content, title, 18);
        add(content, text(message, 16, R.color.music_on_variant), 8);

        MaterialButton button = new MaterialButton(context);
        button.setText("重试");
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setBackgroundTintList(ColorStateList.valueOf(color(R.color.music_primary)));
        button.setTextColor(color(R.color.music_on_primary));
        if (!motionEnabled.getAsBoolean()) button.setRippleColor(ColorStateList.valueOf(Color.TRANSPARENT));
        button.setOnClickListener(view -> retry.run());
        add(content, button, 20);
        return page;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(MeasureSpec.getSize(widthSpec), dp(420));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private TextView text(String content, int size, int color) {
        TextView view = new TextView(context);
        view.setText(content);
        view.setTextSize(size);
        view.setTextColor(color(color));
        return view;
    }

    private void add(LinearLayout layout, View view, int gap) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(gap);
        layout.addView(view, size);
    }

    private int color(int id) {
        return colors.applyAsInt(id);
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
