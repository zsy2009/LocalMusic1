package org.musiccloud.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.appcompat.app.AlertDialog;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

final class NativeViews {
    static final int FILL = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    static final int PASSWORD = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
    static final int MULTILINE = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;

    final Context context;
    private final ThemeColors theme;
    private final BooleanSupplier motionRequested;
    private final DecelerateInterpolator easing = new DecelerateInterpolator(1.4f);

    NativeViews(Context context, ThemeColors theme, BooleanSupplier motionRequested) {
        this.context = context;
        this.theme = theme;
        this.motionRequested = motionRequested;
    }

    int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
    int color(int role) { return theme.color(role); }

    ColorStateList actionColors() {
        return new ColorStateList(new int[][] { new int[] { -android.R.attr.state_enabled }, new int[0] },
                new int[] { ColorUtils.setAlphaComponent(color(R.color.music_on_surface), 97), color(R.color.music_primary) });
    }

    ColorStateList selectionColors() {
        return new ColorStateList(new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                new int[] { color(R.color.music_primary), color(R.color.music_on_variant) });
    }

    GradientDrawable surface(int role, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color(role));
        background.setCornerRadius(dp(radius));
        return background;
    }

    RippleDrawable ripple(int role, int inkRole, int radius) {
        int tint = ColorUtils.setAlphaComponent(color(inkRole), 42);
        return new RippleDrawable(ColorStateList.valueOf(tint), surface(role, radius), surface(role, radius));
    }

    boolean motionEnabled() { return motionRequested.getAsBoolean() && ValueAnimator.areAnimatorsEnabled(); }

    void enter(View view, float x, float y) {
        resetMotion(view);
        if (!motionEnabled()) return;
        view.setAlpha(.65f);
        view.setTranslationX(dp(x));
        view.setTranslationY(dp(y));
        view.animate().alpha(1f).translationX(0f).translationY(0f)
                .setInterpolator(easing).setDuration(210).start();
    }

    void pressFeedback(View view) {
        if (!motionEnabled()) return;
        view.animate().cancel();
        view.setScaleX(.90f);
        view.setScaleY(.90f);
        view.animate().scaleX(1f).scaleY(1f).setInterpolator(easing).setDuration(160).start();
    }

    static void resetMotion(View view) {
        view.animate().cancel();
        view.setAlpha(1f);
        view.setTranslationX(0f);
        view.setTranslationY(0f);
        view.setScaleX(1f);
        view.setScaleY(1f);
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(context);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    ScrollView scroll(View content) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.addView(content, new ScrollView.LayoutParams(FILL, WRAP));
        return scroll;
    }

    void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(FILL, WRAP);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    TextView text(CharSequence value, int size, int role) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color(role));
        text.setLinkTextColor(color(R.color.music_primary));
        return text;
    }

    TextView title(CharSequence value, int size) {
        TextView title = text(value, size, R.color.music_on_surface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        ViewCompat.setAccessibilityHeading(title, true);
        return title;
    }

    MaterialButton button(String label, Runnable action) {
        MaterialButton button = new MaterialButton(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setBackgroundTintList(new ColorStateList(new int[][] { new int[]{-android.R.attr.state_enabled}, new int[0] },
                new int[] { color(R.color.music_surface_high), color(R.color.music_primary) }));
        button.setTextColor(color(R.color.music_on_primary));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    MaterialButton textButton(String label, Runnable action) {
        MaterialButton button = new MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setStrokeColor(ColorStateList.valueOf(color(R.color.music_outline)));
        button.setTextColor(actionColors());
        button.setRippleColor(ColorStateList.valueOf(ColorUtils.setAlphaComponent(color(R.color.music_primary), 42)));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    MaterialButton toggleButton(String label, Runnable action) {
        MaterialButton button = textButton(label, action);
        button.setCheckable(true);
        button.setToggleCheckedStateOnClick(false);
        int[][] states = { new int[] { android.R.attr.state_checked }, new int[0] };
        button.setBackgroundTintList(new ColorStateList(states, new int[] { color(R.color.music_primary_container), Color.TRANSPARENT }));
        button.setTextColor(new ColorStateList(states, new int[] { color(R.color.music_on_primary_container), color(R.color.music_on_surface) }));
        return button;
    }

    ImageButton icon(int drawable, String description, Runnable action) {
        ImageButton button = new ImageButton(context);
        var style = context.obtainStyledAttributes(new int[] { android.R.attr.selectableItemBackgroundBorderless });
        button.setBackground(style.getDrawable(0));
        style.recycle();
        button.setImageResource(drawable);
        button.setImageTintList(new ColorStateList(new int[][] { new int[] { -android.R.attr.state_enabled }, new int[0] },
                new int[] { ColorUtils.setAlphaComponent(color(R.color.music_on_surface), 95), color(R.color.music_on_surface) }));
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setMinimumWidth(dp(48));
        button.setMinimumHeight(dp(48));
        button.setContentDescription(description);
        button.setOnClickListener(view -> { pressFeedback(view); action.run(); });
        return button;
    }

    ImageView cover(int radius) {
        ImageView view = new ImageView(context);
        view.setBackground(surface(R.color.music_primary_container, radius));
        view.setClipToOutline(true);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    void styleSeekBar(SeekBar seek) {
        ColorStateList active = actionColors();
        int track = ColorUtils.blendARGB(color(R.color.music_surface_high), color(R.color.music_outline), .38f);
        int secondary = ColorUtils.setAlphaComponent(color(R.color.music_primary), 96);
        seek.setProgressTintList(active);
        seek.setThumbTintList(active);
        seek.setSecondaryProgressTintList(ColorStateList.valueOf(secondary));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(track));
        seek.setSplitTrack(false);
        if (seek.getBackground() instanceof RippleDrawable ripple) {
            ((RippleDrawable) ripple.mutate()).setColor(
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(color(R.color.music_primary), 48)));
        }
    }

    LinearProgressIndicator linearProgress(int trackRole) {
        LinearProgressIndicator bar = new LinearProgressIndicator(context);
        bar.setIndicatorColor(color(R.color.music_primary));
        bar.setTrackColor(color(trackRole));
        bar.setTrackStopIndicatorSize(0);
        bar.setIndicatorTrackGapSize(0);
        bar.setTrackCornerRadius(dp(4));
        return bar;
    }

    CircularProgressIndicator circularProgress() {
        CircularProgressIndicator spinner = new CircularProgressIndicator(context);
        spinner.setIndeterminate(true);
        spinner.setIndicatorColor(color(R.color.music_primary));
        spinner.setTrackColor(Color.TRANSPARENT);
        return spinner;
    }

    TextInputLayout field(String hint, int type, String initial) {
        TextInputLayout field = new TextInputLayout(context, null, com.google.android.material.R.attr.textInputOutlinedStyle);
        field.setHint(hint);
        field.setBoxStrokeColorStateList(new ColorStateList(
                new int[][] { new int[] { -android.R.attr.state_enabled }, new int[] { android.R.attr.state_focused },
                        new int[] { android.R.attr.state_hovered }, new int[0] },
                new int[] { ColorUtils.setAlphaComponent(color(R.color.music_outline), 100), color(R.color.music_primary),
                        color(R.color.music_on_variant), color(R.color.music_outline) }));
        field.setDefaultHintTextColor(ColorStateList.valueOf(color(R.color.music_on_variant)));
        field.setHintTextColor(ColorStateList.valueOf(color(R.color.music_primary)));
        field.setStartIconTintList(ColorStateList.valueOf(color(R.color.music_on_variant)));
        field.setEndIconTintList(ColorStateList.valueOf(color(R.color.music_on_variant)));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) field.setCursorColor(ColorStateList.valueOf(color(R.color.music_primary)));
        TextInputEditText input = new TextInputEditText(field.getContext());
        input.setInputType(type);
        input.setText(initial);
        input.setTextColor(color(R.color.music_on_surface));
        if ((type & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0) input.setMinLines(4);
        else input.setSingleLine(true);
        field.addView(input, new LinearLayout.LayoutParams(FILL, WRAP));
        if (type == PASSWORD) field.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
        return field;
    }

    static String value(TextInputLayout field) { return field.getEditText().getText().toString(); }

    static void truncate(TextView text, int lines) {
        text.setMaxLines(lines);
        text.setEllipsize(TextUtils.TruncateAt.END);
    }

    MaterialAlertDialogBuilder dialog(String title) {
        return new MusicCloudDialogBuilder(this, title);
    }

    LinearLayout form() {
        LinearLayout fields = column();
        fields.setPadding(dp(24), dp(12), dp(24), dp(20));
        return fields;
    }

    void formDialog(String title, LinearLayout fields, String submit, Consumer<AlertDialog> save) {
        AlertDialog dialog = dialog(title).setView(scroll(fields))
                .setPositiveButton(submit, null).setNegativeButton(android.R.string.cancel, null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> save.accept(dialog)));
        dialog.show();
    }

    void clickable(View view, Runnable action) {
        var style = context.obtainStyledAttributes(new int[] { android.R.attr.selectableItemBackground });
        view.setForeground(style.getDrawable(0));
        style.recycle();
        view.setFocusable(true);
        view.setOnClickListener(target -> action.run());
    }
}
