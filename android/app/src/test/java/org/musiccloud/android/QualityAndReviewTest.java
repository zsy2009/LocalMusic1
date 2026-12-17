package org.musiccloud.android;

import android.app.Activity;
import android.content.ClipboardManager;
import android.view.View;

import androidx.appcompat.app.AlertDialog;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w320dp-h640dp-xhdpi")
public class QualityAndReviewTest {
    @Test public void sourceUsesRealPrecisionAndOptionsFollowServer() throws Exception {
        JSONObject info = new JSONObject().put("is_lossless", true).put("sample_rate", 192000)
                .put("bits_per_sample", 24).put("bit_rate", 5000000)
                .put("available_qualities", new JSONArray(List.of("high", "original", "hires", "hires", "other")));
        AudioQuality quality = new AudioQuality(info);
        assertEquals(List.of("original", "hires", "high"), quality.available);
        assertArrayEquals(new String[] { "原声 · 192kHz/24bit", "Hi-Res · 96kHz/24bit", "无损 · 44.1kHz/16bit",
                "高品质 · MP3 320kbps", "标准 · AAC 120kbps" }, quality.labels(AudioQuality.KEYS));
        info.put("sample_rate", 44100).put("bits_per_sample", 16);
        assertEquals("原声 · 44.1kHz/16bit", new AudioQuality(info).label("original"));
        info.put("is_lossless", false).put("bit_rate", 319990);
        assertEquals("原声 · 44.1kHz/320kbps", new AudioQuality(info).label("original"));
        assertEquals("原声 · 88.2kHz", new AudioQuality(new JSONObject().put("sample_rate", 88200)).label("original"));
        assertEquals("原声 · 256kbps", new AudioQuality(new JSONObject().put("bit_rate", 256000)).label("original"));
        assertEquals(AudioQuality.UNKNOWN.label("original"), new AudioQuality(new JSONObject()).label("original"));
    }

    @Test public void qualityChoicesRefreshWhileDialogIsOpen() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            NativeViews ui = views(controller.get());
            CharSequence[] labels = AudioQuality.UNKNOWN.labels(AudioQuality.KEYS);
            var dialog = ui.dialog("默认音质").setSingleChoiceItems(labels, 2, null).show();
            var list = dialog.getListView();
            labels[0] = new AudioQuality(new JSONObject().put("sample_rate", 192000)
                    .put("bits_per_sample", 24)).label("original");
            list.invalidateViews();
            assertEquals("原声 · 192kHz/24bit", list.getItemAtPosition(0));
            assertEquals(2, list.getCheckedItemPosition());
            dialog.dismiss();
        }
    }

    @Test public void reviewCopiesExactlyDisplayedSongsAndSupportsSelection() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            NativeViews ui = views(activity);
            var clipboard = activity.getSystemService(ClipboardManager.class);
            var songs = MusicCatalog.songs(new JSONArray()
                    .put(new JSONObject().put("SongID", 1).put("Title", "Гей, соколи")
                            .put("Artists", new JSONArray(List.of("Володимир Вермінський"))))
                    .put(new JSONObject().put("SongID", 2).put("Title", "Соколи")
                            .put("Artists", new JSONArray(List.of("Pikardijska Tercia", "合唱团"))))
                    .put(new JSONObject().put("SongID", 3).put("Title", "Прощай навеки,\nпоследняя любовь")));
            String expected = "以下是我最近的歌曲\n请根据歌曲的名称与演唱艺人信息，专业、深刻且幽默风趣地锐评下我的听歌品味，并解析下我的内心世界"
                    + "\n歌名:Гей, соколи;歌手:Володимир Вермінський\n歌名:Соколи;歌手:Pikardijska Tercia、合唱团"
                    + "\n歌名:Прощай навеки, последняя любовь;歌手:未知歌手";
            assertEquals(expected, MusicReview.prompt(songs));
            var preview = MusicReview.show(ui, songs);
            assertFalse(clipboard.hasPrimaryClip());
            preview.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertEquals(expected, clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            try (CoverImages covers = new CoverImages(MusicCloudApi.get(activity))) {
                var actions = (LibraryScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{LibraryScreen.Actions.class}, (proxy, method, args) -> null);
                LibraryScreen screen = new LibraryScreen(ui, covers, actions, () -> { });
                activity.setContentView(screen.view);
                var rows = List.of(LibraryScreen.Row.song(songs.get(1), true, false, 2),
                        LibraryScreen.Row.song(songs.get(0), true, false, 1));
                View review = field(screen, "review");
                screen.show("曲库", "", LibraryScreen.Group.SONGS, true, false, true, false, false,
                        rows, "", false, false, false);
                assertEquals(View.GONE, review.getVisibility());
                screen.show("喜欢的音乐", "", LibraryScreen.Group.SONGS, false, false, true, false, true,
                        rows, "", false, false, false);
                assertEquals(View.VISIBLE, review.getVisibility());
                screen.reviewSongs();
                copyLatest();
                assertEquals(MusicReview.prompt(List.of(songs.get(1), songs.get(0))),
                        clipboard.getPrimaryClip().getItemAt(0).getText().toString());
                screen.show("歌单", "Соколи", LibraryScreen.Group.PLAYLISTS, false, true, true, false, true,
                        rows, "", false, false, false);
                screen.selection(true, Set.of(2L), false, 2);
                screen.reviewSongs();
                copyLatest();
                assertEquals(MusicReview.prompt(List.of(songs.get(1))),
                        clipboard.getPrimaryClip().getItemAt(0).getText().toString());
                screen.show("歌单", "", LibraryScreen.Group.PLAYLISTS, false, true, true, false, true,
                        List.of(), "", false, false, false);
                assertEquals(View.GONE, review.getVisibility());
            }
        }
    }

    private static void copyLatest() {
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(dialog.isShowing());
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
    }

    private static View field(LibraryScreen screen, String name) throws Exception {
        var field = LibraryScreen.class.getDeclaredField(name);
        field.setAccessible(true);
        return (View) field.get(screen);
    }

    private static NativeViews views(Activity activity) {
        activity.setTheme(R.style.MusicCloudTheme);
        return new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
    }
}
