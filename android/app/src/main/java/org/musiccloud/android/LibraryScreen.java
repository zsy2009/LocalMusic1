package org.musiccloud.android;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.List;

import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

final class LibraryScreen {
    enum Group { SONGS, FOLDERS, PLAYLISTS }

    interface Actions {
        void search(String query);
        void group(Group group);
        void back();
        void locate();
        void newPlaylist();
        void open(Row row);
        void more(View anchor, Row row);
    }

    record Row(MusicCatalog.Song song, MusicCatalog.Playlist playlist, String folder, String title, String subtitle,
               int icon, boolean favorite, boolean current) {
        static Row song(MusicCatalog.Song song, boolean favorite, boolean current) {
            return new Row(song, null, null, song.title(), song.subtitle(), R.drawable.ic_music_note, favorite, current);
        }
        static Row folder(String folder, int count) {
            return new Row(null, null, folder, folder.isEmpty() ? "未分组" : folder, count + " 首歌曲", R.drawable.ic_folder, false, false);
        }
        static Row playlist(MusicCatalog.Playlist list) {
            return new Row(null, list, null, list.name(), "", R.drawable.ic_queue, false, false);
        }
        boolean sameItem(Row other) {
            if (song != null) return other.song != null && song.id() == other.song.id();
            if (playlist != null) return other.playlist != null && playlist.id() == other.playlist.id();
            return folder.equals(other.folder);
        }
    }

    final LinearLayout view;
    private final NativeViews ui;
    private final TextView title;
    private final TextView count;
    private final TextView status;
    private final TextInputLayout search;
    private final ImageButton back;
    private final ImageButton locate;
    private final View create;
    private final View retry;
    private final CircularProgressIndicator spinner;
    private final ChipGroup filters;
    private final FrameLayout results;
    private final RecyclerView list;
    private final LinearLayoutManager layout;
    private final SongAdapter adapter;
    private boolean updatingControls;
    private int navigationOffset;
    private long pendingLocation;

    LibraryScreen(NativeViews ui, CoverImages covers, Actions actions, Runnable refresh) {
        this.ui = ui;
        view = ui.column();
        view.setFocusableInTouchMode(true);

        LinearLayout header = ui.row();
        header.setPadding(ui.dp(16), ui.dp(4), ui.dp(8), ui.dp(2));
        back = ui.icon(R.drawable.ic_back, "返回上一级", actions::back);
        header.addView(back, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        title = ui.title("曲库", 30);
        NativeViews.truncate(title, 1);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        count = ui.text("", 13, R.color.music_on_variant);
        count.setPaddingRelative(ui.dp(8), 0, ui.dp(6), 0);
        header.addView(count);
        locate = ui.icon(R.drawable.ic_locate, ui.context.getString(R.string.locate_track), actions::locate);
        header.addView(locate, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        view.addView(header);

        search = ui.field(ui.context.getString(R.string.search_music), InputType.TYPE_CLASS_TEXT, "");
        search.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_FILLED);
        search.setBoxCornerRadii(ui.dp(22), ui.dp(22), ui.dp(22), ui.dp(22));
        search.setBoxBackgroundColorStateList(new ColorStateList(new int[][] { new int[] { android.R.attr.state_focused }, new int[0] },
                new int[] { ui.color(R.color.music_surface_high), ui.color(R.color.music_surface_low) }));
        search.setBoxStrokeWidth(0);
        search.setBoxStrokeWidthFocused(0);
        search.setHintEnabled(false);
        search.getEditText().setHint(R.string.search_music);
        search.getEditText().setHintTextColor(ui.color(R.color.music_on_variant));
        search.getEditText().setMinHeight(ui.dp(48));
        search.setStartIconDrawable(R.drawable.ic_search);
        search.setEndIconMode(TextInputLayout.END_ICON_CLEAR_TEXT);
        search.getEditText().setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.getEditText().setOnEditorActionListener((field, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            hideKeyboard();
            return true;
        });
        search.getEditText().addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!updatingControls) actions.search(s.toString());
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(FILL, WRAP);
        searchParams.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(6));
        view.addView(search, searchParams);

        filters = new ChipGroup(ui.context);
        filters.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        filters.setSingleSelection(true);
        filters.setSelectionRequired(true);
        String[] names = { "全部歌曲", "文件夹", ui.context.getString(R.string.playlist) };
        for (Group group : Group.values()) {
            Chip chip = new Chip(ui.context);
            chip.setId(View.generateViewId());
            chip.setCheckable(true);
            chip.setText(names[group.ordinal()]);
            chip.setCheckedIconVisible(false);
            chip.setChipStrokeWidth(0);
            chip.setTextColor(new ColorStateList(new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                    new int[] { ui.color(R.color.music_on_primary_container), ui.color(R.color.music_on_variant) }));
            chip.setChipBackgroundColor(new ColorStateList(new int[][] { new int[] { android.R.attr.state_checked }, new int[0] },
                    new int[] { ui.color(R.color.music_primary_container), ui.color(R.color.music_surface_low) }));
            filters.addView(chip);
        }
        filters.setOnCheckedStateChangeListener((chips, ids) -> {
            if (!updatingControls && !ids.isEmpty()) {
                int index = chips.indexOfChild(chips.findViewById(ids.get(0)));
                if (index >= 0) actions.group(Group.values()[index]);
            }
        });
        view.addView(filters, new LinearLayout.LayoutParams(FILL, WRAP));
        create = ui.textButton("新建歌单", actions::newPlaylist);
        LinearLayout.LayoutParams createParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        createParams.setMarginStart(ui.dp(16));
        view.addView(create, createParams);

        results = new FrameLayout(ui.context);
        list = new RecyclerView(ui.context);
        list.setClipToPadding(false);
        list.setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(8));
        list.setItemAnimator(null);
        layout = new LinearLayoutManager(ui.context);
        list.setLayoutManager(layout);
        adapter = new SongAdapter(covers, actions);
        list.setAdapter(adapter);
        results.addView(list, new FrameLayout.LayoutParams(FILL, FILL));

        LinearLayout message = ui.column();
        message.setGravity(Gravity.CENTER);
        message.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        spinner = new CircularProgressIndicator(ui.context);
        spinner.setIndeterminate(true);
        spinner.setIndicatorColor(ui.color(R.color.music_primary));
        status = ui.text("", 15, R.color.music_on_variant);
        status.setGravity(Gravity.CENTER);
        message.addView(spinner);
        ui.add(message, status, 12);
        retry = ui.textButton("重试", refresh);
        message.addView(retry);
        results.addView(message, new FrameLayout.LayoutParams(FILL, WRAP, Gravity.CENTER));
        view.addView(results, new LinearLayout.LayoutParams(FILL, 0, 1));
    }

    void show(String heading, String query, Group group, boolean showGroups, boolean canGoBack,
              boolean allowLocate, boolean allowCreate, List<Row> rows, String message, boolean loading,
              boolean failed, boolean resetScroll) {
        updatingControls = true;
        title.setText(heading);
        back.setVisibility(canGoBack ? View.VISIBLE : View.GONE);
        locate.setVisibility(allowLocate ? View.VISIBLE : View.GONE);
        create.setVisibility(allowCreate ? View.VISIBLE : View.GONE);
        count.setText(rows.isEmpty() ? "" : ui.context.getString(rows.get(0).song != null
                ? R.string.library_song_count : R.string.library_group_count, rows.size()));
        if (!query.contentEquals(NativeViews.value(search))) search.getEditText().setText(query);
        filters.setVisibility(showGroups ? View.VISIBLE : View.GONE);
        filters.check(filters.getChildAt(group.ordinal()).getId());
        updatingControls = false;
        boolean showStatus = rows.isEmpty();
        status.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        status.setText(message);
        spinner.setVisibility(showStatus && loading ? View.VISIBLE : View.GONE);
        retry.setVisibility(showStatus && failed ? View.VISIBLE : View.GONE);
        adapter.submitList(rows, () -> {
            if (pendingLocation > 0 && scrollTo(pendingLocation)) pendingLocation = 0;
            else if (resetScroll) layout.scrollToPositionWithOffset(0, 0);
            if (navigationOffset != 0) {
                ui.enter(results, navigationOffset, 0);
                navigationOffset = 0;
            }
        });
    }

    void animateNavigation(boolean forward) { navigationOffset = forward ? 12 : -12; }

    List<MusicCatalog.Song> visibleSongs() {
        List<MusicCatalog.Song> songs = new ArrayList<>();
        for (Row row : adapter.getCurrentList()) if (row.song != null) songs.add(row.song);
        return songs;
    }

    boolean containsSong(long id) {
        for (Row row : adapter.getCurrentList()) if (row.song != null && row.song.id() == id) return true;
        return false;
    }

    void reveal(long id) {
        pendingLocation = id;
    }

    private boolean scrollTo(long id) {
        List<Row> rows = adapter.getCurrentList();
        for (int index = 0; index < rows.size(); index++) {
            MusicCatalog.Song song = rows.get(index).song;
            if (song == null || song.id() != id) continue;
            int margin = index == 0 ? 0 : Math.max(0, (list.getHeight() - ui.dp(68)) / 2);
            ui.scrollTo(list, layout, index, margin);
            return true;
        }
        return false;
    }

    void hideKeyboard() {
        ui.context.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
        search.getEditText().clearFocus();
        view.requestFocus();
    }

    private final class SongAdapter extends ListAdapter<Row, RowHolder> {
        private final CoverImages covers;
        private final Actions actions;

        SongAdapter(CoverImages covers, Actions actions) {
            super(new DiffUtil.ItemCallback<>() {
                @Override public boolean areItemsTheSame(Row first, Row second) { return first.sameItem(second); }
                @Override public boolean areContentsTheSame(Row first, Row second) { return first.equals(second); }
            });
            this.covers = covers;
            this.actions = actions;
        }

        @Override public RowHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            LinearLayout row = ui.row();
            row.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
            row.setMinimumHeight(ui.dp(68));
            row.setPadding(ui.dp(8), ui.dp(5), 0, ui.dp(5));
            ImageView cover = ui.cover(13);
            row.addView(cover, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            LinearLayout labels = ui.column();
            labels.setPaddingRelative(ui.dp(12), 0, ui.dp(8), 0);
            TextView name = ui.text("", 16, R.color.music_on_surface);
            TextView subtitle = ui.text("", 13, R.color.music_on_variant);
            NativeViews.truncate(name, 1);
            NativeViews.truncate(subtitle, 1);
            labels.addView(name);
            labels.addView(subtitle);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
            ImageView favorite = new ImageView(ui.context);
            favorite.setImageResource(R.drawable.ic_favorite);
            favorite.setImageTintList(ColorStateList.valueOf(ui.color(R.color.music_primary)));
            favorite.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(favorite, new LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)));
            ImageButton more = ui.icon(R.drawable.ic_more, "更多操作", () -> { });
            row.addView(more, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            RowHolder holder = new RowHolder(row, cover, name, subtitle, favorite, more);
            ui.clickable(row, () -> {
                int position = holder.getBindingAdapterPosition();
                if (position != RecyclerView.NO_POSITION) actions.open(getItem(position));
            });
            more.setOnClickListener(anchor -> {
                int position = holder.getBindingAdapterPosition();
                if (position != RecyclerView.NO_POSITION) actions.more(anchor, getItem(position));
            });
            return holder;
        }

        @Override public void onBindViewHolder(RowHolder holder, int position) {
            Row row = getItem(position);
            holder.name.setText(row.title);
            holder.name.setTypeface(null, row.current ? Typeface.BOLD : Typeface.NORMAL);
            holder.name.setTextColor(ui.color(row.current ? R.color.music_on_primary_container : R.color.music_on_surface));
            holder.subtitle.setText(row.subtitle);
            holder.subtitle.setVisibility(row.subtitle.isEmpty() ? View.GONE : View.VISIBLE);
            holder.itemView.setBackground(row.current ? ui.surface(R.color.music_primary_container, 16) : null);
            holder.itemView.setSelected(row.current);
            holder.favorite.setVisibility(row.favorite ? View.VISIBLE : View.GONE);
            holder.more.setVisibility(row.folder == null ? View.VISIBLE : View.INVISIBLE);
            holder.more.setContentDescription(row.title + " · 更多操作");
            covers.show(holder.cover, row.song == null ? "" : row.song.cover(), row.icon);
        }

        @Override public void onViewRecycled(RowHolder holder) { covers.cancel(holder.cover); }
    }

    private static final class RowHolder extends RecyclerView.ViewHolder {
        final ImageView cover;
        final TextView name;
        final TextView subtitle;
        final ImageView favorite;
        final ImageButton more;
        RowHolder(View item, ImageView cover, TextView name, TextView subtitle, ImageView favorite, ImageButton more) {
            super(item);
            this.cover = cover;
            this.name = name;
            this.subtitle = subtitle;
            this.favorite = favorite;
            this.more = more;
        }
    }
}
