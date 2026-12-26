package org.musiccloud.android;

import android.app.Activity;
import android.view.View;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LyricTranslationTest {
    @Test public void translationFollowsOriginalRowsAndNeverChangesClipboardSource() throws Exception {
        var content = PlaybackScreen.Lyrics.parse(
                "[offset:100]\r\n[00:08.20][00:01]Blue box\r\n\r\n[00:03]原文");
        assertEquals(List.of("1", "3", "1"), content.lines().stream().map(PlaybackScreen.Lyric::row).toList());
        assertEquals(900, content.lines().get(0).time());
        assertEquals("2", PlaybackScreen.Lyrics.parse("[ar:test]\n\nBlue box").lines().get(0).row());
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            var ui = new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PlaybackScreen.Actions.class}, (proxy, method, args) -> null);
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                PlaybackScreen screen = new PlaybackScreen(ui, covers, actions);
                screen.showLyrics(true);
                screen.lyrics(content, "", false);
                JSONObject rows = new JSONObject().put("1", "蓝盒子");
                screen.translation(true, false, false, rows);
                assertEquals("Blue box\n\n原文", screen.lyricsText());
                var field = PlaybackScreen.class.getDeclaredField("lyricList");
                field.setAccessible(true);
                RecyclerView list = (RecyclerView) field.get(screen);
                layout(list);
                assertEquals("Blue box\n蓝盒子", text(list, 0));
                assertEquals("原文", text(list, 1));
                assertEquals("Blue box\n蓝盒子", text(list, 2));
                screen.translation(false, false, false, rows);
                layout(list);
                assertEquals("Blue box", text(list, 0));
                assertEquals("Blue box\n\n原文", screen.lyricsText());
            }
        }
    }

    private static void layout(RecyclerView list) {
        int size = View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY);
        list.measure(size, size);
        list.layout(0, 0, 1200, 1200);
    }

    private static String text(RecyclerView list, int index) {
        return ((TextView) list.findViewHolderForAdapterPosition(index).itemView).getText().toString();
    }
}
