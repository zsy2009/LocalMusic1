package org.musiccloud.android;

import android.view.Gravity;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.radiobutton.MaterialRadioButton;

import android.icu.text.CollationKey;
import android.icu.text.Collator;
import android.icu.text.RuleBasedCollator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

final class SongSorting {
    enum Field {
        TITLE("歌曲名称"), ARTIST("艺人名称"), ALBUM("专辑名称"), ADDED("添加时间"), CUSTOM("自定义顺序");
        final String label;
        Field(String label) { this.label = label; }
    }

    record Order(Field field, boolean descending) {
        void sort(List<LibraryScreen.Row> rows) {
            if (field == Field.CUSTOM) return;
            if (field == Field.ADDED) {
                Comparator<LibraryScreen.Row> added = Comparator.comparingLong(LibraryScreen.Row::addedAt);
                rows.sort((descending ? added.reversed() : added).thenComparingLong(row -> row.song().id()));
                return;
            }
            Collator names = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
            if (names instanceof RuleBasedCollator rules) rules.setNumericCollation(true);
            var keys = new HashMap<String, CollationKey>();
            List<NamedRow> sorted = new ArrayList<>(rows.size());
            for (LibraryScreen.Row row : rows) {
                var song = row.song();
                String artist = song.artistNames().isEmpty() ? song.artists() : song.artistNames().get(0);
                sorted.add(new NamedRow(row, keys.computeIfAbsent(artist, names::getCollationKey),
                        keys.computeIfAbsent(song.album(), names::getCollationKey),
                        keys.computeIfAbsent(song.title(), names::getCollationKey)));
            }
            Comparator<NamedRow> byName = switch (field) {
                case ARTIST -> Comparator.comparing(NamedRow::artist).thenComparing(NamedRow::album).thenComparing(NamedRow::title);
                case TITLE -> Comparator.comparing(NamedRow::title).thenComparing(NamedRow::artist).thenComparing(NamedRow::album);
                case ALBUM -> Comparator.comparing(NamedRow::album).thenComparing(NamedRow::artist).thenComparing(NamedRow::title);
                default -> throw new IllegalStateException();
            };
            sorted.sort((descending ? byName.reversed() : byName).thenComparingLong(row -> row.row.song().id()));
            for (int i = 0; i < sorted.size(); i++) rows.set(i, sorted.get(i).row);
        }
    }

    private record NamedRow(LibraryScreen.Row row, CollationKey artist, CollationKey album, CollationKey title) { }

    static void choose(NativeViews ui, Order order, boolean custom, Consumer<Order> select, Runnable edit) {
        LinearLayout form = ui.form();
        RadioGroup fields = new RadioGroup(ui.context);
        EnumMap<Field, MaterialRadioButton> choices = new EnumMap<>(Field.class);
        for (Field field : Field.values()) {
            if (field == Field.CUSTOM && !custom) continue;
            choices.put(field, radio(ui, fields, field.label));
        }
        fields.check(choices.get(order.field).getId());
        form.addView(fields);

        RadioGroup direction = new RadioGroup(ui.context);
        direction.setOrientation(LinearLayout.HORIZONTAL);
        var ascending = radio(ui, direction, "升序");
        var descending = radio(ui, direction, "降序");
        direction.check((order.descending ? descending : ascending).getId());
        direction.setVisibility(order.field == Field.CUSTOM ? View.GONE : View.VISIBLE);
        if (custom) fields.setOnCheckedChangeListener((group, id) -> direction.setVisibility(
                choices.get(Field.CUSTOM).isChecked() ? View.GONE : View.VISIBLE));
        form.addView(direction);

        var builder = ui.dialog("歌曲排序").setView(ui.scroll(form))
                .setPositiveButton("应用", (dialog, which) -> {
                    for (var choice : choices.entrySet()) {
                        if (choice.getValue().isChecked()) select.accept(new Order(choice.getKey(), descending.isChecked()));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null);
        if (custom) builder.setNeutralButton("调整顺序", (dialog, which) -> edit.run());
        builder.show();
    }

    private static MaterialRadioButton radio(NativeViews ui, RadioGroup group, String label) {
        MaterialRadioButton button = new MaterialRadioButton(ui.context);
        button.setId(View.generateViewId());
        button.setText(label);
        ui.styleCompound(button);
        group.addView(button);
        return button;
    }

    static void edit(NativeViews ui, List<MusicCatalog.Song> source, BiConsumer<AlertDialog, List<Long>> save) {
        LinearLayout form = ui.form();
        form.addView(ui.text("长按可拖动。点更多可直接移到指定位置。", 14, R.color.music_on_variant));
        RecyclerView list = new RecyclerView(ui.context);
        list.setLayoutManager(new LinearLayoutManager(ui.context));
        list.setItemAnimator(null);
        List<MusicCatalog.Song> songs = new ArrayList<>(source);
        class Editor extends RecyclerView.Adapter<EditorRow> {
            private final ItemTouchHelper drag = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                    ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
                @Override public boolean onMove(RecyclerView recycler, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) {
                    return move(from.getBindingAdapterPosition(), to.getBindingAdapterPosition());
                }
                @Override public void onSwiped(RecyclerView.ViewHolder holder, int direction) { }
            });

            private boolean move(int from, int to) {
                if (from < 0 || to < 0 || to >= songs.size() || from == to) return false;
                songs.add(to, songs.remove(from));
                notifyItemMoved(from, to);
                return true;
            }

            private void moveToPosition(int from) {
                if (from == RecyclerView.NO_POSITION) return;
                LinearLayout controls = ui.form();
                var field = ui.field(ui.context.getString(R.string.song_order_position_range, songs.size()),
                        InputType.TYPE_CLASS_NUMBER, Integer.toString(from + 1));
                field.getEditText().setSelectAllOnFocus(true);
                controls.addView(field);
                ui.formDialog(songs.get(from).title(), controls, "移动", dialog -> {
                    int position;
                    try { position = Integer.parseInt(NativeViews.value(field).trim()); }
                    catch (NumberFormatException error) { position = 0; }
                    if (position < 1 || position > songs.size()) {
                        field.setError(ui.context.getString(R.string.song_order_position_range, songs.size()));
                        return;
                    }
                    if (move(from, position - 1)) list.scrollToPosition(position - 1);
                    dialog.dismiss();
                });
            }

            @Override public EditorRow onCreateViewHolder(ViewGroup parent, int type) {
                LinearLayout row = ui.row();
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
                TextView title = ui.text("", 15, R.color.music_on_surface);
                NativeViews.truncate(title, 2);
                row.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
                EditorRow holder = new EditorRow(row, title);
                var up = ui.textButton("↑", () -> {
                    int from = holder.getBindingAdapterPosition();
                    if (move(from, from - 1)) list.scrollToPosition(from - 1);
                });
                up.setContentDescription("上移");
                row.addView(up);
                var down = ui.textButton("↓", () -> {
                    int from = holder.getBindingAdapterPosition();
                    if (move(from, from + 1)) list.scrollToPosition(from + 1);
                });
                down.setContentDescription("下移");
                row.addView(down);
                var more = ui.icon(R.drawable.ic_more, "移动到指定位置", () -> moveToPosition(holder.getBindingAdapterPosition()));
                row.addView(more, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
                return holder;
            }

            @Override public void onBindViewHolder(EditorRow holder, int position) {
                MusicCatalog.Song song = songs.get(position);
                holder.title.setText(ui.context.getString(R.string.song_order_row, song.title(), song.artists()));
            }

            @Override public int getItemCount() { return songs.size(); }
        }
        Editor editor = new Editor();
        list.setAdapter(editor);
        editor.drag.attachToRecyclerView(list);
        int height = Math.min(ui.dp(400), ui.context.getResources().getDisplayMetrics().heightPixels / 2);
        form.addView(list, new LinearLayout.LayoutParams(FILL, height));
        AlertDialog dialog = ui.dialog("调整自定义顺序").setView(form)
                .setPositiveButton("保存", null).setNegativeButton(android.R.string.cancel, null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            List<Long> ids = new ArrayList<>(songs.size());
            for (MusicCatalog.Song song : songs) ids.add(song.id());
            save.accept(dialog, ids);
        });
    }

    private static final class EditorRow extends RecyclerView.ViewHolder {
        final TextView title;
        EditorRow(View row, TextView title) {
            super(row);
            this.title = title;
        }
    }

    private SongSorting() { }
}
