package org.musiccloud.android;

import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.shape.MaterialShapeDrawable;
import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.musiccloud.android.MusicCloudApi.text;
import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

final class RegionPicker {
    private final MainActivity activity;
    private final NativeViews ui;
    private final BottomSheetDialog dialog;
    private final TextView current;
    private final TextView step;
    private final TextView breadcrumb;
    private final TextInputLayout filter;
    private final ImageButton back;
    private final ListView list;
    private final CircularProgressIndicator spinner;
    private final TextView message;
    private final MaterialButton retry;
    private final MaterialButton save;
    private final RegionAdapter adapter = new RegionAdapter();
    private final List<WeatherRegion> path = new ArrayList<>();
    private final Map<String, List<WeatherRegion>> loaded = new HashMap<>();
    private List<WeatherRegion> options = Collections.emptyList();
    private int generation;
    private boolean saving;

    RegionPicker(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
        dialog = new BottomSheetDialog(activity);
        LinearLayout panel = ui.column();
        panel.setFocusableInTouchMode(true);
        panel.setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(12));
        panel.setBackground(ui.surface(R.color.music_surface, 24));

        LinearLayout toolbar = ui.row();
        back = ui.icon(R.drawable.ic_down, "关闭", this::back);
        toolbar.addView(back, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        TextView title = ui.title("选择天气地区", 21);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        ui.add(panel, toolbar, 0);
        current = ui.text("当前天气地区", 13, R.color.music_on_variant);
        String saved = WeatherRegion.profilePath(activity.profile);
        current.setText(saved.isEmpty() ? "" : "当前 · " + saved);
        current.setVisibility(saved.isEmpty() ? View.GONE : View.VISIBLE);
        ui.add(panel, current, 6);
        breadcrumb = ui.text("", 15, R.color.music_primary);
        ui.add(panel, breadcrumb, 7);
        step = ui.title("", 17);
        ui.add(panel, step, 11);

        filter = ui.field("筛选当前列表", InputType.TYPE_CLASS_TEXT, "");
        filter.setStartIconDrawable(R.drawable.ic_search);
        filter.setEndIconMode(TextInputLayout.END_ICON_CLEAR_TEXT);
        filter.getEditText().addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) { filterOptions(); }
            @Override public void afterTextChanged(Editable value) { }
        });
        ui.add(panel, filter, 8);

        FrameLayout area = new FrameLayout(activity);
        list = new ListView(activity);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, index, id) -> {
            if (saving) return;
            path.add(adapter.getItem(index));
            render();
        });
        area.addView(list, new FrameLayout.LayoutParams(FILL, FILL));
        LinearLayout status = ui.column();
        status.setGravity(Gravity.CENTER);
        spinner = new CircularProgressIndicator(activity);
        spinner.setIndeterminate(true);
        spinner.setIndicatorColor(ui.color(R.color.music_primary));
        status.addView(spinner, new LinearLayout.LayoutParams(WRAP, WRAP));
        message = ui.text("", 15, R.color.music_on_variant);
        message.setGravity(Gravity.CENTER);
        ui.add(status, message, 8);
        retry = ui.textButton("重试", this::render);
        status.addView(retry);
        area.addView(status, new FrameLayout.LayoutParams(FILL, WRAP, Gravity.CENTER));
        panel.addView(area, new LinearLayout.LayoutParams(FILL, 0, 1));

        save = ui.button("设为天气地区", this::save);
        ui.add(panel, save, 5);
        dialog.setContentView(panel);
        dialog.getOnBackPressedDispatcher().addCallback(new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { back(); }
        });
        dialog.setOnDismissListener(ignored -> generation++);
    }

    void show() {
        int height = Math.round(activity.getResources().getDisplayMetrics().heightPixels * .86f);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.getBehavior().setMaxHeight(height);
        dialog.getBehavior().setSkipCollapsed(true);
        dialog.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
        dialog.show();
        FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet.getBackground() instanceof MaterialShapeDrawable shape) {
            shape.setFillColor(android.content.res.ColorStateList.valueOf(ui.color(R.color.music_surface)));
            shape.setElevation(0f);
        }
        ViewGroup.LayoutParams params = sheet.getLayoutParams();
        params.height = FILL;
        sheet.setLayoutParams(params);
        render();
    }

    private void render() {
        int request = ++generation;
        WeatherRegion selected = selected();
        boolean root = selected == null;
        boolean leaf = !root && !selected.hasChildren();
        back.setImageResource(root ? R.drawable.ic_down : R.drawable.ic_back);
        back.setContentDescription(root ? "关闭" : "返回上一级");
        current.setVisibility(root && current.length() > 0 ? View.VISIBLE : View.GONE);
        breadcrumb.setText(WeatherRegion.displayPath(path));
        breadcrumb.setVisibility(root ? View.GONE : View.VISIBLE);
        String level = root ? "country" : selected.nextLevel();
        step.setText(leaf ? "确认天气地区" : switch (level) {
            case "province" -> "选择省级地区";
            case "city" -> "选择城市";
            case "district" -> "选择区县";
            default -> "选择国家或地区";
        });
        hideKeyboard();
        options = Collections.emptyList();
        filter.getEditText().setText("");
        adapter.show(options);
        save.setVisibility(leaf || (!root && "city".equals(selected.level())) ? View.VISIBLE : View.GONE);
        save.setText(leaf ? "设为天气地区" : !root ? "使用「" + selected.label() + "」" : "设为天气地区");
        filter.setVisibility(View.GONE);
        if (leaf) {
            status("", false, false);
            return;
        }
        String endpoint = WeatherRegion.optionsPath(path);
        List<WeatherRegion> cached = loaded.get(endpoint);
        if (cached != null) { showOptions(cached); return; }
        status("正在加载地区…", true, false);
        activity.request(owner -> parse(activity.api.list(owner, endpoint), level), result -> {
            if (!dialog.isShowing() || generation != request) return;
            loaded.put(endpoint, result);
            showOptions(result);
        }, error -> {
            if (dialog.isShowing() && generation == request) status(error, false, true);
        });
    }

    static List<WeatherRegion> parse(JSONArray result, String level) {
        List<WeatherRegion> data = new ArrayList<>(result.length());
        for (int index = 0; index < result.length(); index++) {
            JSONObject object = result.optJSONObject(index);
            if (object == null) continue;
            WeatherRegion item = WeatherRegion.from(object, level);
            if (!item.label().isEmpty() && !item.key().isEmpty()) data.add(item);
        }
        return data;
    }

    private void showOptions(List<WeatherRegion> entries) {
        options = entries;
        filter.setVisibility(entries.isEmpty() ? View.GONE : View.VISIBLE);
        if (entries.isEmpty() && selected() != null) {
            step.setText("确认天气地区");
            save.setText("设为天气地区");
            save.setVisibility(View.VISIBLE);
            status("", false, false);
        } else filterOptions();
    }

    private void filterOptions() {
        String keyword = NativeViews.value(filter).trim().toLowerCase(Locale.ROOT);
        List<WeatherRegion> visible = new ArrayList<>();
        for (WeatherRegion option : options) if (option.matches(keyword)) visible.add(option);
        adapter.show(visible);
        list.setSelection(0);
        status(visible.isEmpty() ? "当前列表没有匹配的地区" : "", false, false);
    }

    private void status(String label, boolean loading, boolean failed) {
        spinner.setVisibility(loading ? View.VISIBLE : View.GONE);
        retry.setVisibility(failed ? View.VISIBLE : View.GONE);
        message.setText(label);
        message.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void hideKeyboard() {
        activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(filter.getWindowToken(), 0);
        filter.getEditText().clearFocus();
    }

    private WeatherRegion selected() { return path.isEmpty() ? null : path.get(path.size() - 1); }

    private void back() {
        if (saving) return;
        if (path.isEmpty()) dialog.dismiss();
        else {
            path.remove(path.size() - 1);
            render();
        }
    }

    private void save() {
        if (path.isEmpty() || saving) return;
        JSONObject payload = WeatherRegion.payload(path);
        saving = true;
        save.setEnabled(false);
        hideKeyboard();
        activity.request(owner -> activity.api.put(owner, "/api/users/me/location", payload), result -> {
            dialog.dismiss();
            activity.refreshProfile();
        }, error -> {
            saving = false;
            save.setEnabled(true);
            if (options.isEmpty()) status(error, false, false);
            else activity.notify(error);
        });
    }

    private final class RegionAdapter extends BaseAdapter {
        private List<WeatherRegion> entries = Collections.emptyList();

        void show(List<WeatherRegion> values) { entries = values; notifyDataSetChanged(); }
        @Override public int getCount() { return entries.size(); }
        @Override public WeatherRegion getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View view, ViewGroup parent) {
            LinearLayout row;
            if (view instanceof LinearLayout recycled) row = recycled;
            else {
                row = ui.row();
                row.setMinimumHeight(ui.dp(52));
                row.setPaddingRelative(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
                row.addView(ui.text("", 16, R.color.music_on_surface), new LinearLayout.LayoutParams(0, WRAP, 1));
                row.addView(ui.text("", 14, R.color.music_primary));
            }
            WeatherRegion item = getItem(position);
            ((TextView) row.getChildAt(0)).setText(item.label());
            boolean active = !item.adcode().isEmpty() && item.adcode().equals(text(activity.profile, "LocationAdcode"));
            ((TextView) row.getChildAt(1)).setText(active ? "当前" : item.hasChildren() ? "›" : "");
            return row;
        }
    }
}
