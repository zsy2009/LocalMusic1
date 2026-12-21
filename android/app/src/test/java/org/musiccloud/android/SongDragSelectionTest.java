package org.musiccloud.android;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowChoreographer;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w390dp-h840dp-xhdpi")
public class SongDragSelectionTest {
    private ActivityController<Activity> controller;
    private CoverImages covers;
    private LibraryScreen screen;
    private RecyclerView list;
    private LinearLayoutManager layout;
    private final Set<Long> selected = new HashSet<>();
    private final List<LibraryScreen.Row> songs = new ArrayList<>();
    private long downTime;
    private int opened;

    @Before public void setup() throws Exception {
        // Advance rendering with the test clock instead of draining all animation frames at once.
        ShadowChoreographer.setPaused(true);
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
        controller = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = controller.get();
        activity.setTheme(R.style.MusicCloudTheme);
        NativeViews ui = new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
        covers = new CoverImages(MusicCloudApi.get(activity));
        var actions = (LibraryScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{LibraryScreen.Actions.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "select" -> {
                            long id = ((LibraryScreen.Row) args[0]).song().id();
                            if (!selected.add(id)) selected.remove(id);
                            screen.selection(true, selected, false, id);
                            return true;
                        }
                        case "toggleSongs" -> {
                            for (Object id : (List<?>) args[0]) {
                                if (!selected.add((Long) id)) selected.remove(id);
                            }
                            screen.selection(true, selected, false, -1);
                        }
                        case "open" -> opened++;
                    }
                    return null;
                });
        screen = new LibraryScreen(ui, covers, actions, () -> { });
        activity.setContentView(screen.view);
        var field = LibraryScreen.class.getDeclaredField("list");
        field.setAccessible(true);
        list = (RecyclerView) field.get(screen);
        layout = (LinearLayoutManager) list.getLayoutManager();
        populate(90);
    }

    private void populate(int size) {
        // Submit a new list, never mutate the one currently displayed by ListAdapter.
        songs.clear();
        for (long id = 1; id <= size; id++) {
            var song = new MusicCatalog.Song(id, "Song " + id, List.of("Artist"), "", "", "", 1000, false, false, 0);
            songs.add(LibraryScreen.Row.song(song, false, false, id));
        }
        show(false);
    }

    @After public void close() {
        controller.close();
        covers.close();
    }

    private void show(boolean groups) {
        screen.show("音乐", "", LibraryScreen.Group.SONGS, groups, !groups, true, false, !groups,
                new ArrayList<>(songs), "", false, false, true);
        idle(100);
    }

    @Test public void longPressKeepsSameRowInPlaceWithOrWithoutFilters() {
        for (boolean groups : new boolean[]{false, true}) {
            show(groups);
            list.scrollBy(0, 850);
            int pos = layout.findFirstVisibleItemPosition() + 1;
            int before = screenY(pos);
            hold(pos);
            idle(750);
            assertEquals(Set.of(pos + 1L), selected);
            assertEquals(before, screenY(pos));
            touch(MotionEvent.ACTION_UP, center(pos));
            selected.clear();
            screen.selection(false, selected, false, -1);
            idle(80);
            assertEquals(before, screenY(pos));
        }
        assertEquals(0, opened);
    }

    @Test public void skippingRowsReversingAndDeselectingPreserveEarlierChoices() {
        selected.addAll(Set.of(5L, 9L));
        screen.selection(true, selected, false, 0);
        idle(80);
        hold(3);
        touch(MotionEvent.ACTION_MOVE, center(6));
        assertEquals(Set.of(4L, 5L, 6L, 7L, 9L), selected);
        touch(MotionEvent.ACTION_MOVE, center(1));
        assertEquals(Set.of(2L, 3L, 4L, 5L, 9L), selected);
        touch(MotionEvent.ACTION_UP, center(1));
        hold(1);
        touch(MotionEvent.ACTION_MOVE, center(5));
        assertEquals(Set.of(9L), selected);
        touch(MotionEvent.ACTION_MOVE, center(2));
        assertEquals(Set.of(4L, 5L, 9L), selected);
        touch(MotionEvent.ACTION_UP, center(2));
        assertEquals(0, opened);
    }

    @Test public void stationaryFingerAtEitherEdgeAcceleratesAndStopsOnReleaseOrCancel() {
        hold(2);
        touch(MotionEvent.ACTION_MOVE, list.getHeight() + 10);
        idle(250);
        int early = list.computeVerticalScrollOffset();
        assertTrue(early > 0);
        idle(750);
        int later = list.computeVerticalScrollOffset();
        assertTrue("Scrolled " + early + "px after 250ms and " + later + "px after 1s, selected " + selected,
                later > 4 * early);
        for (long id = 3; id <= layout.findLastVisibleItemPosition() + 1; id++) assertTrue(selected.contains(id));
        touch(MotionEvent.ACTION_UP, list.getHeight() + 10);
        idle(200);
        assertEquals(later, list.computeVerticalScrollOffset());

        int pos = layout.findFirstVisibleItemPosition() + 3;
        hold(pos);
        touch(MotionEvent.ACTION_MOVE, -10);
        idle(400);
        int reverse = list.computeVerticalScrollOffset();
        assertTrue(reverse < later);
        assertFalse(selected.contains(pos + 1L));
        touch(MotionEvent.ACTION_CANCEL, -10);
        idle(300);
        assertEquals(reverse, list.computeVerticalScrollOffset());
        assertEquals(0, opened);
    }

    @Test public void dragToBothEndsWithoutLiftingOrLosingEarlierChoices() {
        selected.add(85L);
        screen.selection(true, selected, false, 0);
        layout.scrollToPositionWithOffset(40, 0);
        idle(100);
        hold(43);
        touch(MotionEvent.ACTION_MOVE, list.getHeight());
        idle(3200);
        assertFalse(list.canScrollVertically(1));
        assertEquals(47, selected.size());
        for (long id = 44; id <= 90; id++) assertTrue(selected.contains(id));

        touch(MotionEvent.ACTION_MOVE, list.getHeight() / 2f);
        int offset = list.computeVerticalScrollOffset();
        idle(200);
        assertEquals(offset, list.computeVerticalScrollOffset());
        touch(MotionEvent.ACTION_MOVE, 0);
        idle(5200);
        assertFalse(list.canScrollVertically(-1));
        touch(MotionEvent.ACTION_UP, 0);
        assertEquals(45, selected.size());
        assertTrue(selected.contains(85L));
        for (long id = 1; id <= 44; id++) assertTrue(selected.contains(id));
    }

    @Test public void rapidReversalsInLargePartiallySelectedLibraryMatchExpectedRange() {
        populate(10000);
        for (long id = 1; id <= songs.size(); id += 3) selected.add(id);
        screen.selection(true, selected, false, 0);
        layout.scrollToPositionWithOffset(5000, 0);
        idle(100);
        Random random = new Random(217);
        for (int anchor : new int[]{5003, 5004}) {
            Set<Long> before = new HashSet<>(selected);
            boolean adding = !before.contains(anchor + 1L);
            hold(anchor);
            for (int step = 0; step < 200; step++) {
                int target = 5001 + random.nextInt(7);
                touch(MotionEvent.ACTION_MOVE, center(target));
                if (step % 4 == 0) idle(16);
                Set<Long> expected = new HashSet<>(before);
                for (long id = Math.min(anchor, target) + 1; id <= Math.max(anchor, target) + 1; id++) {
                    if (adding) expected.add(id);
                    else expected.remove(id);
                }
                assertEquals("step " + step, expected, selected);
            }
            touch(MotionEvent.ACTION_CANCEL, 0);
        }
        assertEquals(0, opened);
    }

    @Test public void refreshAndExitDuringAutoScrollStopTheOldGesture() {
        for (boolean refresh : new boolean[]{true, false}) {
            show(false);
            hold(2);
            touch(MotionEvent.ACTION_MOVE, list.getHeight() + 100);
            idle(350);
            assertTrue(list.computeVerticalScrollOffset() > 0);
            if (refresh) {
                populate(30);
            } else {
                selected.clear();
                screen.selection(false, selected, false, -1);
                idle(80);
            }
            int offset = list.computeVerticalScrollOffset();
            Set<Long> saved = new HashSet<>(selected);
            touch(MotionEvent.ACTION_MOVE, list.getHeight());
            idle(800);
            touch(MotionEvent.ACTION_UP, list.getHeight());
            assertEquals(offset, list.computeVerticalScrollOffset());
            assertEquals(saved, selected);
        }
        assertEquals(0, opened);
    }

    @Test @Config(sdk = 26, qualifiers = "w320dp-h480dp-hdpi")
    public void tinyListsAndOutOfBoundsDragsOnOldestSupportedAndroid() {
        for (int size : new int[]{1, 3}) {
            populate(size);
            hold(0);
            touch(MotionEvent.ACTION_MOVE, list.getHeight() * 3f);
            idle(1200);
            assertEquals(size, selected.size());
            assertEquals(0, list.computeVerticalScrollOffset());
            touch(MotionEvent.ACTION_MOVE, -500);
            touch(MotionEvent.ACTION_UP, -500);
            assertEquals(Set.of(1L), selected);
            selected.clear();
            screen.selection(false, selected, false, -1);
        }
        assertEquals(0, opened);
    }

    @Test public void ordinarySwipeStillScrollsWithoutSelecting() {
        touch(MotionEvent.ACTION_DOWN, center(5));
        touch(MotionEvent.ACTION_MOVE, center(3));
        touch(MotionEvent.ACTION_MOVE, 20);
        touch(MotionEvent.ACTION_UP, 20);
        idle(600);
        assertTrue(list.computeVerticalScrollOffset() > 0);
        assertTrue(selected.isEmpty());
    }

    private int screenY(int position) {
        int[] location = new int[2];
        layout.findViewByPosition(position).getLocationOnScreen(location);
        return location[1];
    }

    private float center(int position) {
        View child = layout.findViewByPosition(position);
        return (child.getTop() + child.getBottom()) / 2f;
    }

    private void hold(int position) {
        touch(MotionEvent.ACTION_DOWN, center(position));
        idle(ViewConfiguration.getLongPressTimeout() + 100);
    }

    private void touch(int action, float y) {
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) downTime = now;
        MotionEvent event = MotionEvent.obtain(downTime, now, action, list.getWidth() / 2f, y, 0);
        list.dispatchTouchEvent(event);
        event.recycle();
    }

    private static void idle(long millis) {
        while (millis > 0) {
            shadowOf(Looper.getMainLooper()).idleFor(Math.min(millis, 16), TimeUnit.MILLISECONDS);
            millis -= 16;
        }
    }
}
