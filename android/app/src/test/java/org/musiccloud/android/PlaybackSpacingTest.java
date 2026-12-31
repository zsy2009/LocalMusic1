package org.musiccloud.android;

import android.app.Activity;
import android.graphics.Rect;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w418dp-h975dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PlaybackSpacingTest {
    @Test public void bufferingReversesSmoothlyAndRespectsMotionPreference() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup().visible()) {
            Activity activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            var enabled = new java.util.concurrent.atomic.AtomicBoolean(true);
            NativeViews ui = new NativeViews(activity, new ThemeColors(activity, ""), enabled::get);
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> null);
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                PlaybackScreen screen = new PlaybackScreen(ui, covers, actions);
                activity.setContentView(screen.view);
                layout(screen.view, ui.dp(390), ui.dp(840));
                var heading = (android.widget.TextView) child(screen, "playbackHeading");
                var field = PlaybackScreen.class.getDeclaredField("bufferingMotion");
                field.setAccessible(true);
                var motion = (android.animation.ValueAnimator) field.get(screen);
                screen.controls(true, true, 0, false, "", true, "");
                assertTrue(motion.isStarted());
                motion.setCurrentFraction(.35f);
                float offset = heading.getTranslationX();
                assertTrue(offset > 0);
                screen.controls(true, true, 0, false, "", false, "");
                assertEquals(offset, heading.getTranslationX(), .1f);
                motion.end();
                assertEquals("正在播放", heading.getText().toString());
                assertEquals(0f, heading.getTranslationX(), 0f);
                var unplugged = new LocalPlaybackGate.HeadingStatus("已暂停", " · 耳机已断开");
                screen.controls(false, true, true, true, 0, false, true, "", unplugged, "");
                assertTrue(motion.isStarted());
                motion.setCurrentFraction(.25f);
                assertEquals(.5f, heading.getAlpha(), .01f);
                assertEquals("正在播放", heading.getText().toString());
                motion.setCurrentFraction(.75f);
                assertEquals("已暂停 · 耳机已断开", heading.getText().toString());
                assertEquals(.5f, heading.getAlpha(), .01f);
                motion.end();
                var busy = new LocalPlaybackGate.HeadingStatus("已暂停", " · 音频被占用");
                screen.controls(false, true, true, true, 0, false, true, "", busy, "");
                assertTrue(motion.isStarted());
                motion.setCurrentFraction(.75f);
                assertEquals(busy.fullText(), heading.getText().toString());
                float alpha = heading.getAlpha();
                screen.controls(true, true, 0, false, "", false, "");
                assertTrue(motion.isStarted());
                assertEquals(alpha, heading.getAlpha(), .01f);
                motion.end();
                assertEquals("正在播放", heading.getText().toString());
                assertEquals(1f, heading.getAlpha(), 0f);
                screen.controls(true, true, 0, false, "", true, "");
                enabled.set(false);
                screen.controls(true, true, 0, false, "", true, "");
                assertFalse(motion.isStarted());
                assertEquals("正在播放 · 正在缓冲", heading.getText().toString());
                assertEquals(0f, heading.getTranslationX(), 0f);
            }
        }
    }

    @Test public void transportRippleStaysInsideFullTouchTarget() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            NativeViews ui = new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> null);
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                PlaybackScreen screen = new PlaybackScreen(ui, covers, actions);
                layout(screen.view, ui.dp(390), ui.dp(840));
                layout(screen.mini, ui.dp(390), ui.dp(72));
                for (String name : List.of("next", "previous", "miniNext", "mode", "favorite")) {
                    View button = child(screen, name);
                    assertEquals(name, ui.dp(48), button.getWidth());
                    assertEquals(name, ui.dp(48), button.getHeight());
                    var ripple = (android.graphics.drawable.RippleDrawable) button.getBackground();
                    ripple.setBounds(0, 0, button.getWidth(), button.getHeight());
                    var mask = (android.graphics.drawable.InsetDrawable) ripple.findDrawableByLayerId(android.R.id.mask);
                    assertEquals(name, new Rect(ui.dp(4), ui.dp(4), ui.dp(44), ui.dp(44)),
                            mask.getDrawable().getBounds());
                }
            }
        }
    }

    @Test public void collapsingPanelKeepsArtworkMetadataAndPortraitTransportInPlace() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            NativeViews ui = new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> null);
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                PlaybackScreen screen = new PlaybackScreen(ui, covers, actions);
                screen.song(new MusicCatalog.Song(1, "New Soul", List.of("Yael Naim"), "Yael Naim",
                        "", "", 225000, false, false, 0));
                for (boolean lyrics : new boolean[]{false, true}) {
                    screen.showLyrics(lyrics);
                    for (int[] size : new int[][]{{418, 930}, {320, 560}, {720, 360}, {390, 840}}) {
                        checkPanel(screen, ui, size[0], size[1]);
                    }
                }
                screen.showLyrics(false);
                screen.song(new MusicCatalog.Song(2, "A long song title that wraps onto a second line",
                        List.of("An artist name spanning more than one line"), "", "", "", 200000, false, false, 0));
                checkPanel(screen, ui, 360, 680);
            }
        }
    }

    @Test public void previewKeepsTouchTargetsAndTransportStable() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            NativeViews ui = new NativeViews(activity, new ThemeColors(activity, "#3c6cb4"), () -> false);
            List<String> taps = new ArrayList<>();
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> {
                        taps.add(method.getName());
                        return null;
                    });
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                PlaybackScreen screen = new PlaybackScreen(ui, covers, actions);
                screen.song(new MusicCatalog.Song(1, "男孩们的旅行 (Live)", List.of("冷鸢yousa"),
                        "冷鸢yousa十周年时光标记演唱会 (Live)", "", "", 193000, false, false, 0));
                screen.controls(false, true, 0, false, "无损 · 44.1kHz/16bit", false, "");
                screen.time(32000, 193000, true);
                screen.rhythmPreference(true, false);
                PlaybackPreview preview = screen.preview;
                assertEquals(View.GONE, preview.getVisibility());
                for (int[] size : new int[][]{{418, 930}, {320, 560}, {720, 360}, {390, 840}}) {
                    int width = ui.dp(size[0]), height = ui.dp(size[1]);
                    preview.render("星光 · 小林", false, "", 0);
                    layout(screen.view, width, height);
                    Rect play = bounds(screen, child(screen, "play"));
                    Rect seek = bounds(screen, child(screen, "seek"));
                    assertEquals(View.GONE, preview.badge.getVisibility());
                    preview.render("星光 · 小林", false, "阿夏：这首现场版真好听！", 3);
                    layout(screen.view, width, height);
                    savePreview(screen, size[0]);
                    preview.render("很长的歌名".repeat(24), false, "一条消息".repeat(50), 40);
                    layout(screen.view, width, height);
                    assertEquals(play, bounds(screen, child(screen, "play")));
                    assertEquals(seek, bounds(screen, child(screen, "seek")));
                    assertTrue(preview.queue.getHeight() >= ui.dp(48));
                    assertTrue(preview.chat.getHeight() >= ui.dp(48));
                    assertTrue(preview.track.getWidth() > ui.dp(80));
                    assertTrue(preview.message.getWidth() > ui.dp(80));
                    assertTrue(bounds(screen, preview.badge).right <= width);
                    assertTrue(bounds(screen, preview.chat).bottom <= seek.top);
                    assertTrue(play.bottom <= height);
                    assertTrue(bounds(screen, child(screen, "rhythmToggle")).bottom <= height);
                    assertEquals("40", preview.badge.getText().toString());
                }
                preview.chat.performClick();
                preview.queue.performClick();
                assertEquals(List.of("openRoomChat", "queue"), taps);
                preview.render("星光", true, null, 0);
                assertEquals(View.GONE, preview.chat.getVisibility());
                assertEquals("", preview.message.getText().toString());
                assertTrue(preview.queue.getContentDescription().toString().contains("再听一次"));
                preview.render(null, false, null, 0);
                assertEquals(View.GONE, preview.getVisibility());
            }
        }
    }

    private static void savePreview(PlaybackScreen screen, int width) throws Exception {
        String dir = System.getenv("MC_PREVIEW_OUT");
        if (dir == null) return;
        var image = android.graphics.Bitmap.createBitmap(screen.view.getWidth(), screen.view.getHeight(),
                android.graphics.Bitmap.Config.ARGB_8888);
        screen.view.draw(new android.graphics.Canvas(image));
        try (var stream = new java.io.FileOutputStream(dir + "/preview-" + width + ".png")) {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream);
        }
    }

    private static void checkPanel(PlaybackScreen screen, NativeViews ui, int width, int height) throws Exception {
        View panel = child(screen, "controls");
        View status = child(screen, "playerStatus");
        View rhythm = child(screen, "fullRhythm");
        View seek = child(screen, "seek");
        View play = child(screen, "play");
        View body = child(screen, screen.lyricsVisible() ? "lyricPage" : "artPage");
        screen.rhythmPreference(true, false);
        screen.controls(true, true, 0, false, "无损", false, "播放失败");
        layout(screen.view, ui.dp(width), ui.dp(height));
        int expanded = panel.getHeight();
        int bodyHeight = body.getHeight();
        Rect originalSeek = bounds(screen, seek);
        Rect originalPlay = bounds(screen, play);
        List<Rect> originalDetails = metadataBounds(screen);
        assertEquals(View.VISIBLE, status.getVisibility());
        int statusHeight = status.getHeight();
        assertTrue(statusHeight >= ui.dp(20));
        assertEquals(ui.dp(22), rhythm.getHeight());

        for (int state : new int[]{1, 0, 2, 3, 0, 3, 2, 1, 0}) {
            boolean buffering = (state & 1) != 0;
            boolean enabled = (state & 2) != 0;
            screen.rhythmPreference(enabled, false);
            screen.controls(true, true, 0, false, "无损", buffering, "");
            layout(screen.view, ui.dp(width), ui.dp(height));
            assertEquals(View.GONE, status.getVisibility());
            android.widget.TextView heading = (android.widget.TextView) child(screen, "playbackHeading");
            assertEquals(buffering ? "正在播放 · 正在缓冲" : "正在播放", heading.getText().toString());
            assertEquals(1, heading.getLineCount());
            assertEquals(enabled ? View.VISIBLE : View.GONE, rhythm.getVisibility());
            int saved = statusHeight + (enabled ? 0 : ui.dp(24)) + (!enabled ? ui.dp(8) : 0);
            assertEquals(expanded - saved, panel.getHeight());
            if (!enabled) assertEquals(ui.dp(2), seek.getTop());
            if (width < height) {
                assertEquals(originalSeek, bounds(screen, seek));
                assertEquals(originalPlay, bounds(screen, play));
                assertEquals(bodyHeight + (screen.lyricsVisible() ? saved : 0), body.getHeight());
            }
            assertEquals(originalDetails, metadataBounds(screen));
            if (!screen.lyricsVisible() && width == 418) {
                int gap = bounds(screen, panel).top - bounds(screen, child(screen, "quality")).bottom;
                assertTrue("Gap above expanded panel: " + gap, gap > saved && gap - saved <= ui.dp(48));
            }
        }
        screen.controls(false, true, 0, false, "", false, "");
        layout(screen.view, ui.dp(width), ui.dp(height));
        assertEquals(View.GONE, child(screen, "quality").getVisibility());
        if (!screen.lyricsVisible()) {
            assertEquals(originalDetails.subList(0, originalDetails.size() - 1), metadataBounds(screen));
        }
    }

    @Test public void newHeadingStatusesAndWaitingRoomNeverShiftLayoutAcrossScreenSizes() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            activity.setTheme(R.style.MusicCloudTheme);
            NativeViews ui = new NativeViews(activity, new ThemeColors(activity, "#3c6cb4"), () -> false);
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> null);
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                PlaybackScreen screen = new PlaybackScreen(ui, covers, actions);
                screen.song(new MusicCatalog.Song(1, "New Soul", List.of("Yael Naim"), "Yael Naim",
                        "", "", 225000, false, false, 0));
                String[][] statuses = {
                        {"正在播放", ""},
                        {"正在播放", " · 正在缓冲"},
                        {"正在播放", " · 等待同步"},
                        {"正在播放", " · 正在重连"},
                        {"正在播放", " · 连接中断"},
                        {"已暂停", " · 耳机已断开"},
                        {"已暂停", " · 音频被占用"},
                        {"已暂停", " · 等待重新收听"},
                        {"正在播放", " · 正在重新同步"},
                };
                for (int[] size : new int[][]{{320, 560}, {360, 680}, {390, 840}, {418, 930}, {720, 360}}) {
                    screen.controls(true, true, true, true, 0, false, true, "高品质 · 智能调整",
                            new LocalPlaybackGate.HeadingStatus("正在播放", ""), "");
                    layout(screen.view, ui.dp(size[0]), ui.dp(size[1]));
                    Rect basePlay = bounds(screen, child(screen, "play"));
                    Rect baseSeek = bounds(screen, child(screen, "seek"));
                    List<Rect> baseMeta = metadataBounds(screen);
                    for (String[] st : statuses) {
                        screen.controls(true, true, true, true, 0, false, true, "高品质 · 智能调整",
                                new LocalPlaybackGate.HeadingStatus(st[0], st[1]), "");
                        layout(screen.view, ui.dp(size[0]), ui.dp(size[1]));
                        var heading = (android.widget.TextView) child(screen, "playbackHeading");
                        assertEquals(st[0] + st[1], heading.getText().toString());
                        assertEquals(1, heading.getLineCount());
                        assertEquals(basePlay, bounds(screen, child(screen, "play")));
                        assertEquals(baseSeek, bounds(screen, child(screen, "seek")));
                        assertEquals(baseMeta, metadataBounds(screen));
                    }
                }
                // P0-05: Waiting-for-song-requests UI stays stable and disables invalid controls
                int[] addTapped = {0};
                screen.showRoomWaiting(true, () -> addTapped[0]++);
                layout(screen.view, ui.dp(360), ui.dp(680));
                assertEquals("大家点的歌已播完", ((android.widget.TextView) child(screen, "title")).getText().toString());
                assertEquals("等待下一次点歌", ((android.widget.TextView) child(screen, "artist")).getText().toString());
                assertFalse(child(screen, "seek").isEnabled());
                assertFalse(child(screen, "play").isEnabled());
                assertFalse(child(screen, "next").isEnabled());
                View cta = child(screen, "quality");
                assertEquals(View.VISIBLE, cta.getVisibility());
                assertEquals("＋ 去点歌", ((android.widget.TextView) cta).getText().toString());
                cta.performClick();
                assertEquals(1, addTapped[0]);
            }
        }
    }

    private static List<Rect> metadataBounds(PlaybackScreen screen) throws Exception {
        List<Rect> result = new ArrayList<>();
        if (!screen.lyricsVisible()) {
            for (String name : List.of("cover", "title", "artist", "album", "quality")) {
                View view = child(screen, name);
                if (view.getVisibility() == View.VISIBLE) result.add(bounds(screen, view));
            }
        }
        return result;
    }

    private static View child(PlaybackScreen screen, String name) throws Exception {
        var field = PlaybackScreen.class.getDeclaredField(name);
        field.setAccessible(true);
        return (View) field.get(screen);
    }

    private static Rect bounds(PlaybackScreen screen, View view) {
        Rect rect = new Rect();
        view.getDrawingRect(rect);
        screen.view.offsetDescendantRectToMyCoords(view, rect);
        return rect;
    }

    private static void layout(View root, int width, int height) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
    }
}
