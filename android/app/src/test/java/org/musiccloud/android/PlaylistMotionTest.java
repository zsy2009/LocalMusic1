package org.musiccloud.android;

import android.app.Activity;
import android.os.Looper;
import android.view.View;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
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
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w390dp-h840dp-xhdpi")
public class PlaylistMotionTest {
    private ActivityController<Activity> host;
    private CoverImages covers;
    private LibraryScreen screen;
    private RecyclerView list;
    private LinearLayoutManager layout;
    private boolean motion;

    @Before public void setUp() throws Exception {
        ShadowChoreographer.setPaused(true);
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
        host = Robolectric.buildActivity(Activity.class).setup();
        var activity = host.get();
        activity.setTheme(R.style.MusicCloudTheme);
        var ui = new NativeViews(activity, new ThemeColors(activity, ""), () -> motion);
        covers = new CoverImages(MusicCloudApi.get(activity));
        var actions = (LibraryScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{LibraryScreen.Actions.class}, (proxy, method, args) -> null);
        screen = new LibraryScreen(ui, covers, actions, () -> {});
        activity.setContentView(screen.view);
        var field = LibraryScreen.class.getDeclaredField("list");
        field.setAccessible(true);
        list = (RecyclerView) field.get(screen);
        layout = (LinearLayoutManager) list.getLayoutManager();
        switchTo(0);
        idle(100);
        switchTo(20);
        idle(100);
        assertEquals(0, centerOffset(20), 1);
    }

    @After public void close() {
        host.close();
        covers.close();
    }

    private void switchTo(int index) throws Exception {
        var rows = new ArrayList<LibraryScreen.Row>();
        for (int i = 0; i < 120; i++) {
            var song = new MusicCatalog.Song(i + 1, "Track " + i, List.of("Test"), "", "", "",
                    10000, false, false, i);
            rows.add(LibraryScreen.Row.song(song, false, i == index, i));
        }
        screen.reveal(index + 1);
        screen.show("Playlist", "", LibraryScreen.Group.PLAYLISTS, false, true, true, false,
                true, rows, "", false, false, false);
        // Allow layout frames to release the UI queue while waiting for the async diff.
        var adapter = (ListAdapter<?, ?>) list.getAdapter();
        for (int i = 0; i < 200; i++) {
            if (adapter.getCurrentList().get(index) == rows.get(index)) return;
            Thread.sleep(5);
            idle(16);
        }
        fail("List diff never committed");
    }

    private int centerOffset(int index) {
        View row = layout.findViewByPosition(index);
        assertNotNull(row);
        return row.getTop() + row.getHeight() / 2 - list.getHeight() / 2;
    }

    private static void idle(int millis) {
        for (int i = 0; i < millis; i += 16) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
    }

    @Test public void adjacentSkipsMoveThroughIntermediatePositionsAndRetarget() throws Exception {
        motion = true;
        int distance = centerOffset(21);
        switchTo(21);
        idle(112);
        assertTrue(centerOffset(21) > 0 && centerOffset(21) < distance);
        switchTo(22);
        idle(112);
        switchTo(19);
        idle(480);
        assertEquals(0, centerOffset(19), 1);
        assertTrue(layout.findViewByPosition(19).isSelected());
    }

    @Test public void distantShuffleSettlesQuicklyAndDisabledMotionIsImmediate() throws Exception {
        motion = true;
        switchTo(95);
        idle(96);
        assertTrue(centerOffset(95) > 0);
        idle(400);
        assertEquals(0, centerOffset(95), 1);
        motion = false;
        switchTo(94);
        idle(32);
        assertEquals(0, centerOffset(94), 1);
        assertEquals(RecyclerView.SCROLL_STATE_IDLE, list.getScrollState());
    }
}
