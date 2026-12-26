package org.musiccloud.android;

import android.app.Activity;
import android.view.View;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LyricMotionTest {
    @Test public void followsAfterRebindAndCancelsOnTrackChange() throws Exception {
        try (var host = Robolectric.buildActivity(Activity.class).setup();
             var covers = new CoverImages(MusicCloudApi.get(host.get()))) {
            var activity = host.get();
            activity.setTheme(R.style.MusicCloudTheme);
            var motion = new AtomicBoolean(false);
            var ui = new NativeViews(activity, new ThemeColors(activity, ""), motion::get);
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> null);
            var screen = new PlaybackScreen(ui, covers, actions);
            activity.setContentView(screen.view);
            screen.showLyrics(true);
            var field = PlaybackScreen.class.getDeclaredField("lyricList");
            field.setAccessible(true);
            var list = (RecyclerView) field.get(screen);
            var layout = (LinearLayoutManager) list.getLayoutManager();
            var lrc = new StringBuilder();
            for (int i = 0; i < 40; i++) lrc.append("[00:").append(i).append("]Row ").append(i).append('\n');
            screen.lyrics(PlaybackScreen.Lyrics.parse(lrc.toString()), "", false);
            draw(list, ui);
            screen.time(12000, 40000, true);
            draw(list, ui);
            assertEquals(RecyclerView.SCROLL_STATE_IDLE, list.getScrollState());
            assertEquals(list.getHeight() / 3, layout.findViewByPosition(12).getTop());

            motion.set(true);
            screen.time(13000, 40000, true);
            screen.translation(true, false, false, new JSONObject().put("13", "第十三行"));
            draw(list, ui);
            assertEquals(RecyclerView.SCROLL_STATE_SETTLING, list.getScrollState());
            screen.time(14000, 40000, true);
            screen.lyrics(PlaybackScreen.Lyrics.parse("[00:00]New"), "", false);
            draw(list, ui);
            assertEquals(RecyclerView.SCROLL_STATE_IDLE, list.getScrollState());
            assertEquals(0, layout.findViewByPosition(0).getTop());
            assertEquals("New", screen.lyricsText());
        }
    }

    private static void draw(RecyclerView list, NativeViews ui) {
        int size = View.MeasureSpec.makeMeasureSpec(ui.dp(360), View.MeasureSpec.EXACTLY);
        list.measure(size, size);
        list.layout(0, 0, list.getMeasuredWidth(), list.getMeasuredHeight());
        list.getViewTreeObserver().dispatchOnPreDraw();
    }
}
