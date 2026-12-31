package org.musiccloud.android;

import static org.junit.Assert.assertEquals;
import static org.musiccloud.android.SongSorting.Field.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SongSortingTest {
    private static LibraryScreen.Row row(long id, String album, String title, String... artists) {
        var song = new MusicCatalog.Song(id, title, Arrays.asList(artists), album, "", "", 0, false, false, id);
        return LibraryScreen.Row.song(song, false, false, id);
    }

    private static void check(SongSorting.Field field, boolean descending, Long... ids) {
        var rows = new ArrayList<>(List.of(
                row(3, "Album 2", "Track 2", "B"),
                row(9, "Album 2", "Track 10", "A"),
                row(5, "Album 10", "Track 2", "A"),
                row(10, "Album 2", "Track 2", "A", "C"),
                row(7, "Album 2", "Track 2", "A")));
        new SongSorting.Order(field, descending).sort(rows);
        assertEquals(Arrays.asList(ids), rows.stream().map(r -> r.song().id()).toList());
    }

    @Test public void groupsAndBreaksTiesByNamesBeforeId() {
        check(ARTIST, false, 7L, 10L, 9L, 5L, 3L);
        check(TITLE, false, 7L, 10L, 5L, 3L, 9L);
        check(ALBUM, false, 7L, 10L, 9L, 3L, 5L);
        check(ARTIST, true, 3L, 5L, 9L, 7L, 10L);
        check(TITLE, true, 9L, 3L, 5L, 7L, 10L);
        check(ALBUM, true, 5L, 3L, 9L, 7L, 10L);
    }

    @Test public void handleDragsImmediatelyAndSavesNewOrder() {
        try (var controller = org.robolectric.Robolectric.buildActivity(android.app.Activity.class).setup()) {
            var activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            var ui = new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
            var saved = new ArrayList<Long>();
            SongSorting.edit(ui, List.of(row(1, "", "First").song(), row(2, "", "Second").song(),
                    row(3, "", "Third").song()), (dialog, ids) -> saved.addAll(ids));
            var dialog = (androidx.appcompat.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
            var frame = (android.widget.FrameLayout) dialog.findViewById(androidx.appcompat.R.id.custom);
            var form = (android.widget.LinearLayout) frame.getChildAt(0);
            var list = (androidx.recyclerview.widget.RecyclerView) form.getChildAt(1);
            int width = ui.dp(300), height = ui.dp(240);
            list.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY));
            list.layout(0, 0, width, height);
            var first = (android.widget.LinearLayout) list.getChildAt(0);
            assertEquals(2, first.getChildCount());
            float x = width - ui.dp(24), y = first.getHeight() / 2f;
            long time = android.os.SystemClock.uptimeMillis();
            for (int i = 0; i < 5; i++) {
                var event = android.view.MotionEvent.obtain(time, time + i * 16,
                        i == 0 ? android.view.MotionEvent.ACTION_DOWN : i == 4 ? android.view.MotionEvent.ACTION_UP
                                : android.view.MotionEvent.ACTION_MOVE,
                        x, y + Math.min(i, 3) * first.getHeight() * 0.4f, 0);
                list.dispatchTouchEvent(event);
                event.recycle();
            }
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
            assertEquals(List.of(2L, 1L, 3L), saved);
            dialog.dismiss();
        }
    }

    @Test public void preservesCustomAndDateOrdering() {
        check(CUSTOM, false, 3L, 9L, 5L, 10L, 7L);
        check(ADDED, true, 10L, 9L, 7L, 5L, 3L);
    }
}
