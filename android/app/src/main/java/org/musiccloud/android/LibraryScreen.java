package org.musiccloud.android;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.CheckBox;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import androidx.core.view.OneShotPreDrawListener;
import androidx.core.view.ViewCompat;

import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        void review();
        void open(Row row);
        void more(View anchor, Row row);
        void sort();
        boolean select(Row row);
        void toggleSongs(List<Long> ids);
        void selectAll();
        void selectionActions(View anchor);
    }

    record Row(MusicCatalog.Song song, MusicCatalog.Playlist playlist, String folder, String title, String subtitle,
               int icon, boolean favorite, boolean current, long addedAt) {
        static Row song(MusicCatalog.Song song, boolean favorite, boolean current, long addedAt) {
            return new Row(song, null, null, song.title(), song.subtitle(), R.drawable.ic_music_note,
                    favorite, current, addedAt);
        }
        static Row folder(String folder, int count) {
            return new Row(null, null, folder, folder.isEmpty() ? "未分组" : folder, count + " 首歌曲", R.drawable.ic_folder, false, false, 0);
        }
        static Row playlist(MusicCatalog.Playlist list) {
            return new Row(null, list, null, list.name(), "", R.drawable.ic_queue, false, false, 0);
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
    private final LinearLayout normalHeader;
    private final View review;
    private final ImageButton back;
    private final ImageButton locate;
    private final ImageButton sort;
    private final LinearLayout selectionBar;
    private final TextView selectionTitle;
    private final TextView selectAll;
    private final TextView selectionActions;
    private final View create;
    private final View retry;
    private final CircularProgressIndicator spinner;
    private final ChipGroup filters;
    private final FrameLayout results;
    private final RecyclerView list;
    private final LinearLayoutManager layout;
    private final SongAdapter adapter;
    private final SongDragSelection drag;
    private Header header;
    private boolean selecting;
    private Set<Long> selected = Collections.emptySet();
    private boolean batchBusy;
    private boolean updatingControls;
    private int navigationOffset;
    private long pendingLocation;
    private OneShotPreDrawListener pendingCenter;
    private final PathInterpolator songEasing = new PathInterpolator(.25f, .08f, .25f, 1f);

    LibraryScreen(NativeViews ui, CoverImages covers, Actions actions, Runnable refresh) {
        this.ui = ui;
        view = ui.column();
        view.setFocusableInTouchMode(true);

        // Measure the regular header even while selecting, keeping the rows under the finger.
        FrameLayout controls = new FrameLayout(ui.context);
        view.addView(controls, new LinearLayout.LayoutParams(FILL, WRAP));
        normalHeader = ui.column();
        controls.addView(normalHeader, new FrameLayout.LayoutParams(FILL, WRAP));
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
        sort = ui.icon(R.drawable.ic_sort, "排序", actions::sort);
        header.addView(sort, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        locate = ui.icon(R.drawable.ic_locate, ui.context.getString(R.string.locate_track), actions::locate);
        header.addView(locate, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        normalHeader.addView(header);

        selectionBar = ui.column();
        selectionBar.setPaddingRelative(ui.dp(16), 0, ui.dp(8), 0);
        LinearLayout selectedHeader = ui.row();
        selectedHeader.addView(ui.icon(R.drawable.ic_back, "退出选择", actions::back),
                new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        selectionTitle = ui.title("", 24);
        NativeViews.truncate(selectionTitle, 1);
        selectedHeader.addView(selectionTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        selectionBar.addView(selectedHeader);
        LinearLayout buttons = ui.row();
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        selectAll = ui.textButton("全选", actions::selectAll);
        buttons.addView(selectAll);
        selectionActions = ui.textButton("批量操作", () -> { });
        selectionActions.setOnClickListener(anchor -> actions.selectionActions(anchor));
        buttons.addView(selectionActions);
        selectionBar.addView(buttons);
        controls.addView(selectionBar, new FrameLayout.LayoutParams(FILL, WRAP, Gravity.CENTER_VERTICAL));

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
        LinearLayout searchBar = ui.row();
        searchBar.addView(search, new LinearLayout.LayoutParams(0, WRAP, 1));
        review = ui.textButton("AI 锐评", actions::review);
        review.setPaddingRelative(ui.dp(12), 0, ui.dp(12), 0);
        LinearLayout.LayoutParams reviewParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        reviewParams.setMarginStart(ui.dp(8));
        searchBar.addView(review, reviewParams);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(FILL, WRAP);
        searchParams.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(6));
        normalHeader.addView(searchBar, searchParams);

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
            chip.setRippleColor(ColorStateList.valueOf(
                    androidx.core.graphics.ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 42)));
            filters.addView(chip);
        }
        filters.setOnCheckedStateChangeListener((chips, ids) -> {
            if (!updatingControls && !ids.isEmpty()) {
                int index = chips.indexOfChild(chips.findViewById(ids.get(0)));
                if (index >= 0) actions.group(Group.values()[index]);
            }
        });
        normalHeader.addView(filters, new LinearLayout.LayoutParams(FILL, WRAP));
        create = ui.textButton("新建歌单", actions::newPlaylist);
        LinearLayout.LayoutParams createParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        createParams.setMarginStart(ui.dp(16));
        normalHeader.addView(create, createParams);

        results = new FrameLayout(ui.context);
        list = new RecyclerView(ui.context);
        list.setClipToPadding(false);
        list.setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(8));
        list.setItemAnimator(null);
        layout = new LinearLayoutManager(ui.context);
        list.setLayoutManager(layout);
        adapter = new SongAdapter(covers, actions);
        list.setAdapter(adapter);
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(RecyclerView list, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) {
                    pendingLocation = 0;
                    cancelPendingCenter();
                }
            }
        });
        drag = new SongDragSelection(list, (ids, first, count) -> {
            actions.toggleSongs(ids);
            adapter.notifyItemRangeChanged(first, count, SongAdapter.SELECTION);
        });
        results.addView(list, new FrameLayout.LayoutParams(FILL, FILL));

        LinearLayout message = ui.column();
        message.setGravity(Gravity.CENTER);
        message.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        spinner = ui.circularProgress();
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
              boolean allowLocate, boolean allowCreate, boolean collection, List<Row> rows, String message, boolean loading,
              boolean failed, boolean resetScroll) {
        updatingControls = true;
        header = new Header(heading, !query.trim().isEmpty(), showGroups, canGoBack, allowLocate,
                allowCreate, collection, rows);
        updateHeader();
        if (!query.contentEquals(NativeViews.value(search))) search.getEditText().setText(query);
        filters.check(filters.getChildAt(group.ordinal()).getId());
        updatingControls = false;
        boolean showStatus = rows.isEmpty();
        status.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        status.setText(message);
        spinner.setVisibility(showStatus && loading ? View.VISIBLE : View.GONE);
        retry.setVisibility(showStatus && failed ? View.VISIBLE : View.GONE);
        boolean replace = resetScroll || navigationOffset != 0 || adapter.requiresReplacement(rows);
        if (pendingLocation > 0) {
            long target = pendingLocation;
            if (rows.stream().noneMatch(row -> row.song != null && row.song.id() == target)) pendingLocation = 0;
        }
        if (replace) {
            cancelPendingCenter();
            list.stopScroll();
            adapter.submitList(null);
        }
        adapter.submitList(rows, () -> {
            if (!selecting && pendingLocation > 0 && scrollTo(pendingLocation)) pendingLocation = 0;
            else if (replace) layout.scrollToPositionWithOffset(0, 0);
            if (navigationOffset != 0) {
                ui.enter(results, navigationOffset, 0);
                navigationOffset = 0;
            }
        });
    }

    void selection(boolean mode, Set<Long> ids, boolean busy, long changedId) {
        boolean changedMode = mode != selecting;
        selecting = mode;
        selected = ids;
        batchBusy = busy;
        if (changedMode && !mode) drag.stop();
        if (changedMode) updateHeader();
        else if (mode) updateSelectionBar();
        if (changedMode || (mode && changedId == 0)) {
            adapter.notifyItemRangeChanged(0, adapter.getItemCount(), SongAdapter.SELECTION);
        } else if (mode && changedId > 0) {
            int position = adapter.songPosition(changedId);
            if (position != RecyclerView.NO_POSITION) adapter.notifyItemChanged(position, SongAdapter.SELECTION);
        }
    }

    private void updateHeader() {
        if (header == null) return;
        int total = header.rows.size();
        boolean songs = total > 0 && header.rows.get(0).song != null;
        title.setText(header.heading);
        back.setVisibility(header.canGoBack ? View.VISIBLE : View.GONE);
        locate.setVisibility(header.allowLocate ? View.VISIBLE : View.GONE);
        sort.setVisibility(songs ? View.VISIBLE : View.GONE);
        create.setVisibility(header.allowCreate ? View.VISIBLE : View.GONE);
        normalHeader.setVisibility(selecting ? View.INVISIBLE : View.VISIBLE);
        selectionBar.setVisibility(selecting ? View.VISIBLE : View.INVISIBLE);
        if (selecting) updateSelectionBar();
        count.setText(total == 0 ? "" : ui.context.getString(songs
                ? R.string.library_song_count : R.string.library_group_count, total));
        review.setVisibility(header.collection && songs ? View.VISIBLE : View.GONE);
        search.getEditText().setHint(header.collection && songs ? "搜索歌曲" : ui.context.getString(R.string.search_music));
        filters.setVisibility(header.showGroups ? View.VISIBLE : View.GONE);
    }

    private void updateSelectionBar() {
        if (header == null) return;
        int total = header.rows.size();
        selectionTitle.setText(ui.context.getString(R.string.selected_song_count, selected.size(), total));
        selectAll.setText(total > 0 && selected.size() == total ? "取消全选" : header.filtered ? "全选结果" : "全选");
        selectAll.setEnabled(total > 0);
        selectionActions.setText(batchBusy ? "处理中…" : "批量操作");
        selectionActions.setEnabled(!batchBusy && !selected.isEmpty());
    }

    private record Header(String heading, boolean filtered, boolean showGroups, boolean canGoBack,
                          boolean allowLocate, boolean allowCreate, boolean collection, List<Row> rows) { }

    void reviewSongs() {
        if (header == null || !header.collection) return;
        hideKeyboard();
        List<MusicCatalog.Song> songs = new ArrayList<>();
        for (Row row : header.rows) {
            if (row.song != null && (!selecting || selected.contains(row.song.id()))) songs.add(row.song);
        }
        if (!songs.isEmpty()) MusicReview.show(ui, songs);
    }

    void animateNavigation(boolean forward) { navigationOffset = forward ? 12 : -12; }

    private Set<Long> downloaded = new java.util.HashSet<>();

    boolean downloaded(long song) { return downloaded.contains(song); }

    void downloads(Set<Long> ids) {
        if (downloaded.equals(ids)) return;
        downloaded = ids;
        adapter.notifyItemRangeChanged(0, adapter.getItemCount(), SongAdapter.SELECTION);
    }

    void downloadChanged(long id, boolean cached) {
        if (!(cached ? downloaded.add(id) : downloaded.remove(id))) return;
        int index = adapter.songPosition(id);
        if (index != RecyclerView.NO_POSITION) adapter.notifyItemChanged(index, SongAdapter.SELECTION);
    }

    void reloadCovers() { adapter.notifyItemRangeChanged(0, adapter.getItemCount()); }

    List<MusicCatalog.Song> visibleSongs() {
        List<MusicCatalog.Song> songs = new ArrayList<>();
        for (Row row : adapter.getCurrentList()) if (row.song != null) songs.add(row.song);
        return songs;
    }

    boolean containsSong(long id) {
        return adapter.songPosition(id) != RecyclerView.NO_POSITION;
    }

    void reveal(long id) {
        cancelPendingCenter();
        pendingLocation = id;
    }

    private void cancelPendingCenter() {
        if (pendingCenter != null) pendingCenter.removeListener();
        pendingCenter = null;
    }

    private boolean scrollTo(long id) {
        int index = adapter.songPosition(id);
        if (index == RecyclerView.NO_POSITION) return false;
        if (list.getScrollState() == RecyclerView.SCROLL_STATE_DRAGGING) return true;
        list.stopScroll();
        int margin = index == 0 ? 0 : Math.max(0, (list.getHeight() - ui.dp(68)) / 2);
        if (!ui.motionEnabled() || !list.isShown() || list.getHeight() == 0) {
            layout.scrollToPositionWithOffset(index, margin);
            return true;
        }

        // A distant shuffle target only needs the last part of the approach animated.
        if (layout.findViewByPosition(index) == null) {
            int direction = index < layout.findFirstVisibleItemPosition() ? -1 : 1;
            int travel = Math.min(list.getHeight() / 4, ui.dp(156));
            layout.scrollToPositionWithOffset(index, margin + direction * travel);
            ui.enter(list, 0, direction * 10);
        }

        // ListAdapter commits before RecyclerView lays out the new playing highlight.
        // Measure on the next draw, including any in-flight movement from a previous skip.
        pendingCenter = OneShotPreDrawListener.add(list, () -> {
            pendingCenter = null;
            if (selecting || !list.isShown() || adapter.songPosition(id) != index) return;
            View row = layout.findViewByPosition(index);
            if (row == null || !ui.motionEnabled()) {
                layout.scrollToPositionWithOffset(index, margin);
                return;
            }
            int delta = layout.getDecoratedTop(row) + layout.getDecoratedMeasuredHeight(row) / 2
                    - list.getHeight() / 2;
            if (Math.abs(delta) < 2 || !list.canScrollVertically(Integer.signum(delta))) return;
            int millis = 270 + Math.min(120, 180 * Math.abs(delta) / Math.max(1, list.getHeight()));
            list.smoothScrollBy(0, delta, songEasing, millis);
        });
        list.invalidate();
        return true;
    }

    void hideKeyboard() {
        ui.context.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
        search.getEditText().clearFocus();
        view.requestFocus();
    }

    private final class SongAdapter extends ListAdapter<Row, RowHolder> {
        static final Object SELECTION = new Object();
        private static final int LARGE_LIST = 1024;
        private final CoverImages covers;
        private final Actions actions;
        private final Map<Long, Integer> songPositions = new HashMap<>();

        SongAdapter(CoverImages covers, Actions actions) {
            super(new DiffUtil.ItemCallback<>() {
                @Override public boolean areItemsTheSame(Row first, Row second) { return first.sameItem(second); }
                @Override public boolean areContentsTheSame(Row first, Row second) { return first.equals(second); }
            });
            this.covers = covers;
            this.actions = actions;
        }

        @Override public void onCurrentListChanged(List<Row> previous, List<Row> current) {
            drag.onRowsChanged(current);
            songPositions.clear();
            for (int i = 0; i < current.size(); i++) {
                MusicCatalog.Song song = current.get(i).song;
                if (song != null) songPositions.put(song.id(), i);
            }
        }

        int songPosition(long id) { return songPositions.getOrDefault(id, RecyclerView.NO_POSITION); }

        boolean requiresReplacement(List<Row> next) {
            // A full reversal makes diffing expensive. Keep ordinary insertions and removals incremental.
            int smaller = Math.min(songPositions.size(), next.size());
            if (smaller < LARGE_LIST || next.get(0).song == null) return false;
            int previousPosition = -1;
            int retained = 0;
            for (Row row : next) {
                int position = songPosition(row.song.id());
                if (position == RecyclerView.NO_POSITION) continue;
                if (position < previousPosition) return true;
                previousPosition = position;
                retained++;
            }
            return retained < smaller / 2;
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
            CheckBox check = new CheckBox(ui.context);
            check.setClickable(false);
            check.setFocusable(false);
            check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            check.setButtonTintList(ui.selectionColors());
            row.addView(check, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            RowHolder holder = new RowHolder(row, cover, name, subtitle, favorite, more, check);
            ui.clickable(row, () -> {
                int position = holder.getBindingAdapterPosition();
                if (position != RecyclerView.NO_POSITION) actions.open(getItem(position));
            });
            more.setOnClickListener(anchor -> {
                int position = holder.getBindingAdapterPosition();
                if (position != RecyclerView.NO_POSITION) actions.more(anchor, getItem(position));
            });
            row.setOnLongClickListener(view -> {
                int position = holder.getBindingAdapterPosition();
                if (position == RecyclerView.NO_POSITION) return false;
                Row item = getItem(position);
                if (item.song == null || !actions.select(item)) return false;
                int anchor = songPosition(item.song.id());
                if (anchor != RecyclerView.NO_POSITION) drag.start(anchor, getCurrentList(), selected);
                return true;
            });
            return holder;
        }

        @Override public void onBindViewHolder(RowHolder holder, int position) {
            Row row = getItem(position);
            holder.name.setText(row.title);
            holder.name.setTypeface(null, row.current ? Typeface.BOLD : Typeface.NORMAL);
            holder.subtitle.setText(row.subtitle);
            holder.itemView.setLongClickable(row.song != null);
            holder.favorite.setVisibility(row.favorite ? View.VISIBLE : View.GONE);
            holder.more.setContentDescription(row.title + " · 更多操作");
            covers.show(holder.cover, row.song == null ? "" : row.song.cover(), row.icon);
            bindSelection(holder, row);
        }

        @Override public void onBindViewHolder(RowHolder holder, int position, List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.stream().allMatch(value -> value == SELECTION)) {
                bindSelection(holder, getItem(position));
            } else super.onBindViewHolder(holder, position, payloads);
        }

        private void bindSelection(RowHolder holder, Row row) {
            boolean cached = row.song != null && downloaded.contains(row.song.id());
            holder.subtitle.setCompoundDrawablesRelative(cached ? holder.downloadIcon : null, null, null, null);
            holder.subtitle.setContentDescription(cached ? "已下载 · " + row.subtitle : null);
            holder.subtitle.setVisibility(cached || !row.subtitle.isEmpty() ? View.VISIBLE : View.GONE);
            boolean choosing = selecting && row.song != null;
            boolean checked = choosing && selected.contains(row.song.id());
            boolean highlight = choosing ? checked : row.current;
            holder.name.setTextColor(ui.color(highlight ? R.color.music_on_primary_container : R.color.music_on_surface));
            holder.itemView.setBackground(highlight ? ui.surface(R.color.music_primary_container, 16) : null);
            holder.itemView.setSelected(highlight);
            ViewCompat.setStateDescription(holder.itemView, choosing ? (checked ? "已选中" : "未选中") : null);
            holder.more.setVisibility(choosing ? View.GONE : row.folder == null ? View.VISIBLE : View.INVISIBLE);
            holder.check.setVisibility(choosing ? View.VISIBLE : View.GONE);
            holder.check.setChecked(checked);
        }

        @Override public void onViewRecycled(RowHolder holder) { covers.cancel(holder.cover); }
    }

    private final class RowHolder extends RecyclerView.ViewHolder {
        final ImageView cover;
        final TextView name;
        final TextView subtitle;
        final android.graphics.drawable.Drawable downloadIcon;
        final ImageView favorite;
        final ImageButton more;
        final CheckBox check;
        RowHolder(View item, ImageView cover, TextView name, TextView subtitle, ImageView favorite, ImageButton more, CheckBox check) {
            super(item);
            downloadIcon = ui.context.getDrawable(R.drawable.ic_downloaded).mutate();
            downloadIcon.setTint(ui.color(R.color.music_primary));
            downloadIcon.setAlpha(205);
            downloadIcon.setBounds(0, 0, ui.dp(14), ui.dp(14));
            subtitle.setCompoundDrawablePadding(ui.dp(4));
            this.cover = cover;
            this.name = name;
            this.subtitle = subtitle;
            this.favorite = favorite;
            this.more = more;
            this.check = check;
        }
    }
}
