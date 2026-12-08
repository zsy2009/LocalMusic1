package org.musiccloud.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.shape.MaterialShapeDrawable;
import com.google.android.material.shape.ShapeAppearanceModel;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;

final class ConnectionScreens {
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    private final Context context;
    private final BooleanSupplier motionEnabled;
    private final IntUnaryOperator colors;

    ConnectionScreens(Context context, BooleanSupplier motionEnabled, IntUnaryOperator colors) {
        this.context = context;
        this.motionEnabled = motionEnabled;
        this.colors = colors;
    }

    View activation(String message, boolean connecting, boolean retry, boolean configured,
                    Supplier<String> clipboard, Consumer<String> submit, Runnable settings) {
        Screen screen = new Screen("MusicCloud", null, true);
        LinearLayout content = screen.content;
        ImageView note = new ImageView(context);
        note.setImageResource(R.drawable.ic_music_note);
        note.setImageTintList(ColorStateList.valueOf(color(R.color.music_on_primary_container)));
        note.setBackground(surface(R.color.music_primary_container, 22));
        note.setPadding(dp(17), dp(17), dp(17), dp(17));
        note.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content.addView(note, new LinearLayout.LayoutParams(dp(64), dp(64)));

        String title = connecting ? "正在连接" : retry ? "重新连接" : "开通 MusicCloud";
        if (!configured) title = "无法开通";
        add(content, heading(title), 20);
        if (connecting) {
            LinearProgressIndicator progress = new LinearProgressIndicator(context);
            progress.setIndeterminate(true);
            progress.setTrackThickness(dp(6));
            progress.setTrackCornerRadius(dp(3));
            progress.setIndicatorColor(color(R.color.music_primary));
            progress.setTrackColor(color(R.color.music_secondary_container));
            progress.setContentDescription("正在连接 MusicCloud");
            add(content, progress, 24);
            return screen.page;
        }

        if (!message.isEmpty()) {
            TextView feedback = text(message, 14, R.color.music_on_surface);
            feedback.setBackground(surface(R.color.music_error_container, 16));
            feedback.setPadding(dp(14), dp(12), dp(14), dp(12));
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            add(content, feedback, 14);
        }
        if (!configured) return screen.page;

        if (retry) {
            MaterialButton button = button("重试", true);
            button.setOnClickListener(view -> submit.accept(null));
            add(content, button, 16);
        } else {
            add(content, text("输入安装包配套的开通码，然后登录你的账号。", 16, R.color.music_on_variant), 8);
            TextInputLayout codeField = input("开通码", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            TextInputEditText code = (TextInputEditText) codeField.getEditText();
            code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
            code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            code.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            add(content, codeField, 22);

            MaterialButton activate = button("开通", true);
            activate.setOnClickListener(view -> {
                String value = code.getText().toString().trim();
                if (value.isEmpty()) value = clipboard.get().trim();
                if (value.isEmpty()) {
                    codeField.setError("请输入开通码，或从剪贴板粘贴。");
                    return;
                }
                submit.accept(value);
            });
            code.setOnEditorActionListener((view, action, event) -> {
                if (action != EditorInfo.IME_ACTION_DONE) return false;
                activate.performClick();
                return true;
            });
            MaterialButton paste = button("粘贴开通码", false);
            paste.setOnClickListener(view -> {
                String value = clipboard.get().trim();
                if (value.isEmpty()) {
                    codeField.setError("剪贴板中没有开通码。");
                    return;
                }
                codeField.setError(null);
                code.setText(value);
                code.setSelection(value.length());
            });
            add(content, activate, 14);
            add(content, paste, 2);
        }
        MaterialButton advanced = button("服务器连接", false);
        advanced.setOnClickListener(view -> settings.run());
        add(content, advanced, 4);
        return screen.page;
    }

    View connection(String savedHost, String savedPort, Activation.Settings defaults,
                    Runnable back, BiConsumer<String, String> save) {
        Screen screen = new Screen("服务器连接", back, false);
        LinearLayout content = screen.content;
        add(content, heading("服务器连接"), 0);
        add(content, text("地址或端口留空时，使用安装包中的默认值。", 16, R.color.music_on_variant), 8);

        LinearLayout fields = column();
        fields.setBackground(surface(R.color.music_surface_low, 24));
        fields.setPadding(dp(16), dp(16), dp(16), dp(16));
        add(content, fields, 22);
        TextInputLayout hostField = input("服务器域名或 IPv4 地址", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        TextInputEditText host = (TextInputEditText) hostField.getEditText();
        host.setText(savedHost);
        host.setFilters(new InputFilter[]{new InputFilter.LengthFilter(253)});
        host.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        if (defaults != null) hostField.setHelperText("默认 " + defaults.ipv4);
        add(fields, hostField, 0);

        TextInputLayout portField = input("SSH 端口", InputType.TYPE_CLASS_NUMBER);
        TextInputEditText port = (TextInputEditText) portField.getEditText();
        port.setText(savedPort);
        port.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        port.setImeOptions(EditorInfo.IME_ACTION_DONE);
        if (defaults != null) portField.setHelperText("默认 " + defaults.sshPort);
        add(fields, portField, 16);
        host.setNextFocusForwardId(port.getId());

        MaterialButton saveButton = button("保存连接设置", true);
        saveButton.setOnClickListener(view -> {
            String address = host.getText().toString().trim();
            String number = port.getText().toString().trim();
            hostField.setError(null);
            portField.setError(null);
            if (!address.isEmpty() && !Activation.isRelayAddress(address)) {
                hostField.setError("请输入有效的域名或 IPv4 地址。");
                host.requestFocus();
                return;
            }
            if (!number.isEmpty() && (!number.matches("[0-9]{1,5}") ||
                    !Activation.Settings.validPort(Integer.parseInt(number)))) {
                portField.setError("请输入 1 至 65535 的端口。");
                port.requestFocus();
                return;
            }
            save.accept(address, number);
        });
        port.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            saveButton.performClick();
            return true;
        });
        add(content, saveButton, 18);
        MaterialButton reset = button("使用默认设置", false);
        reset.setOnClickListener(view -> {
            host.setText("");
            port.setText("");
            hostField.setError(null);
            portField.setError(null);
        });
        add(content, reset, 2);
        return screen.page;
    }

    private final class Screen {
        final LinearLayout page = column();
        final LinearLayout content = new LinearLayout(context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(MeasureSpec.getSize(widthSpec), dp(460));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };

        Screen(String label, Runnable back, boolean centered) {
            page.setBackgroundColor(color(R.color.music_surface));
            page.setFocusableInTouchMode(true);
            ViewCompat.setAccessibilityPaneTitle(page, label);
            MaterialToolbar bar = new MaterialToolbar(context);
            if (back != null) {
                bar.setNavigationIcon(R.drawable.ic_arrow_back);
                bar.setNavigationIconTint(color(R.color.music_on_surface));
                bar.setNavigationContentDescription("返回");
                bar.setNavigationOnClickListener(view -> back.run());
            } else {
                bar.setTitle(label);
                bar.setTitleTextColor(color(R.color.music_on_surface));
            }
            page.addView(bar, new LinearLayout.LayoutParams(MATCH, dp(60)));

            ScrollView scroll = new ScrollView(context);
            scroll.setFillViewport(true);
            page.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
            FrameLayout frame = new FrameLayout(context);
            frame.setPadding(dp(20), dp(20), dp(20), dp(20));
            scroll.addView(frame, new ScrollView.LayoutParams(MATCH, WRAP));
            content.setOrientation(LinearLayout.VERTICAL);
            frame.addView(content, new FrameLayout.LayoutParams(MATCH, WRAP,
                    centered ? Gravity.CENTER : Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        }
    }

    private TextInputLayout input(String label, int type) {
        TextInputLayout field = new TextInputLayout(context, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        field.setHint(label);
        field.setBoxStrokeColor(color(R.color.music_primary));
        field.setHintTextColor(ColorStateList.valueOf(color(R.color.music_primary)));
        TextInputEditText input = new TextInputEditText(field.getContext());
        input.setId(View.generateViewId());
        input.setInputType(type);
        input.setTextColor(color(R.color.music_on_surface));
        input.setSingleLine(true);
        input.setMinHeight(dp(56));
        input.setSaveEnabled(false);
        field.addView(input, new LinearLayout.LayoutParams(MATCH, WRAP));
        return field;
    }

    private MaterialButton button(String label, boolean filled) {
        Context buttonContext = filled ? context : new ContextThemeWrapper(context,
                com.google.android.material.R.style.ThemeOverlay_Material3_Button_TextButton);
        MaterialButton button = new MaterialButton(buttonContext, null,
                com.google.android.material.R.attr.materialButtonStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(52));
        if (filled) {
            button.setCornerRadius(dp(26));
            button.setBackgroundTintList(ColorStateList.valueOf(color(R.color.music_primary)));
            button.setTextColor(color(R.color.music_on_primary));
        } else button.setTextColor(color(R.color.music_primary));
        if (!motionEnabled.getAsBoolean()) button.setRippleColor(ColorStateList.valueOf(Color.TRANSPARENT));
        return button;
    }

    private TextView heading(String content) {
        TextView heading = text(content, 32, R.color.music_on_surface);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        ViewCompat.setAccessibilityHeading(heading, true);
        return heading;
    }

    private TextView text(String content, int size, int color) {
        TextView text = new TextView(context);
        text.setText(content);
        text.setTextSize(size);
        text.setTextColor(color(color));
        return text;
    }

    private MaterialShapeDrawable surface(int color, int radius) {
        MaterialShapeDrawable shape = new MaterialShapeDrawable(
                ShapeAppearanceModel.builder().setAllCornerSizes(dp(radius)).build());
        shape.setFillColor(ColorStateList.valueOf(color(color)));
        return shape;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private void add(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(MATCH, WRAP);
        size.topMargin = dp(gap);
        parent.addView(child, size);
    }

    private int color(int id) {
        return colors.applyAsInt(id);
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
