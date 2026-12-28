package org.musiccloud.android;

import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckedTextView;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.shape.MaterialShapeDrawable;

final class MusicCloudDialogBuilder extends MaterialAlertDialogBuilder {
    private final NativeViews ui;

    MusicCloudDialogBuilder(NativeViews ui, String title) {
        super(ui.context);
        this.ui = ui;
        setTitle(title);
        if (getBackground() instanceof MaterialShapeDrawable shape) {
            MaterialShapeDrawable surface = new MaterialShapeDrawable(shape.getShapeAppearanceModel());
            surface.setFillColor(ColorStateList.valueOf(ui.color(R.color.music_surface_high)));
            setBackground(surface);
        } else {
            setBackground(ui.surface(R.color.music_surface_high, 24));
        }
    }

    @Override public MaterialAlertDialogBuilder setItems(CharSequence[] items, DialogInterface.OnClickListener listener) {
        return super.setAdapter(choices(items, false), listener);
    }

    @Override public MaterialAlertDialogBuilder setSingleChoiceItems(CharSequence[] items, int checked,
            DialogInterface.OnClickListener listener) {
        return super.setSingleChoiceItems(choices(items, true), checked, listener);
    }

    private ArrayAdapter<CharSequence> choices(CharSequence[] values, boolean singleChoice) {
        int style = singleChoice ? androidx.appcompat.R.styleable.AlertDialog_singleChoiceItemLayout
                : androidx.appcompat.R.styleable.AlertDialog_listItemLayout;
        int fallback = singleChoice ? android.R.layout.select_dialog_singlechoice : android.R.layout.select_dialog_item;
        var attributes = getContext().obtainStyledAttributes(null, androidx.appcompat.R.styleable.AlertDialog,
                androidx.appcompat.R.attr.alertDialogStyle, 0);
        int layout = attributes.getResourceId(style, fallback);
        attributes.recycle();
        return new ArrayAdapter<>(getContext(), layout, android.R.id.text1, values) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                View row = super.getView(position, recycled, parent);
                TextView label = row.findViewById(android.R.id.text1);
                label.setTextColor(ui.color(R.color.music_on_surface));
                if (label instanceof CheckedTextView choice) choice.setCheckMarkTintList(ui.selectionColors());
                return row;
            }
        };
    }

    @Override public AlertDialog create() {
        AlertDialog dialog = super.create();
        dialog.create();
        Window window = dialog.getWindow();
        if (window != null) {
            DisplayMetrics dm = getContext().getResources().getDisplayMetrics();
            window.setLayout(Math.min(ui.dp(560), dm.widthPixels), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        // Prevent AppCompat ButtonBarLayout's 16dp peek minimumHeight from clipping stacked buttons
        // when contentPanel or customPanel fills the dialog height.
        View buttonPanel = dialog.findViewById(androidx.appcompat.R.id.buttonPanel);
        if (buttonPanel instanceof ViewGroup group && group.getChildCount() == 1) {
            View bar = group.getChildAt(0);
            ViewGroup.LayoutParams barParams = bar.getLayoutParams();
            group.removeViewAt(0);
            FrameLayout guard = new FrameLayout(getContext()) {
                @Override protected void onMeasure(int widthSpec, int heightSpec) {
                    super.onMeasure(widthSpec, heightSpec);
                    int cap = getResources().getDisplayMetrics().heightPixels * 2 / 5;
                    setMinimumHeight(Math.min(getMeasuredHeight(), cap));
                }
            };
            guard.addView(bar, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            group.addView(guard, barParams);
        }
        colorText(dialog.findViewById(androidx.appcompat.R.id.alertTitle));
        colorText(dialog.findViewById(android.R.id.message));
        colorButton(dialog.getButton(DialogInterface.BUTTON_POSITIVE));
        colorButton(dialog.getButton(DialogInterface.BUTTON_NEGATIVE));
        colorButton(dialog.getButton(DialogInterface.BUTTON_NEUTRAL));
        ListView list = dialog.getListView();
        if (list != null) list.setSelector(new RippleDrawable(rippleColor(), null, new ColorDrawable(Color.WHITE)));
        return dialog;
    }

    private void colorText(TextView view) {
        if (view == null) return;
        view.setTextColor(ui.color(R.color.music_on_surface));
        view.setLinkTextColor(ui.color(R.color.music_primary));
    }

    private void colorButton(Button button) {
        if (button == null) return;
        button.setTextColor(ui.actionColors());
        if (button instanceof MaterialButton material) material.setRippleColor(rippleColor());
        else if (button.getBackground() instanceof RippleDrawable ripple) {
            ((RippleDrawable) ripple.mutate()).setColor(rippleColor());
        }
    }

    private ColorStateList rippleColor() {
        return ColorStateList.valueOf(ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 42));
    }
}
