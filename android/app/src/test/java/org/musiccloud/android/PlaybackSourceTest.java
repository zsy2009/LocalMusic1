package org.musiccloud.android;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomnavigation.BottomNavigationView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.musiccloud.android.PlaybackSource.Kind;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w320dp-h640dp-xhdpi")
public class PlaybackSourceTest {
    private static MusicCatalog.Song song(int id) {
        return new MusicCatalog.Song(id, "Track " + id, List.of("A", "B"), "Album", "Folder",
                "", 100000, false, false, id);
    }

    @Test public void backgroundTransitionsKeepSourceAcrossQualityChangesAndAccounts() {
        var prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test", Context.MODE_PRIVATE);
        var favorites = new PlaybackSource(Kind.FAVORITES, 0, "", "");
        var list = new PlaybackSource(Kind.PLAYLIST, 17, "歌单 A", "track");
        var prior = song(1).mediaItem("original", favorites.metadata(10));
        PlaybackSource.remember(prefs, prior);
        assertEquals(favorites, PlaybackSource.read(prefs, 10, song(1), null));
        var sameSong = song(1).mediaItem("high", list.metadata(10));
        assertEquals(list, PlaybackSource.read(prefs, 10, song(1), sameSong));
        PlaybackSource.remember(prefs, sameSong);
        assertEquals(list, PlaybackSource.read(prefs, 10, song(1), null));
        var next = PlaybackService.withQuality(song(2).mediaItem("high", list.metadata(10)), "lossless");
        PlaybackSource.remember(prefs, next);
        assertEquals(2, PlaybackSource.lastSong(prefs, 10, 1));
        assertEquals(list, PlaybackSource.read(prefs, 10, song(2), null));
        assertEquals(3, PlaybackSource.lastSong(prefs, 11, 3));
        assertEquals(Kind.FOLDER, PlaybackSource.read(prefs, 11, song(2), null).kind());
        assertTrue(list.sameView(new PlaybackSource(Kind.PLAYLIST, 17, "改名后", "track")));
        assertFalse(list.sameView(new PlaybackSource(Kind.PLAYLIST, 18, "歌单 A", "track")));
        for (var source : List.of(PlaybackSource.ALL, PlaybackSource.home(song(2)),
                new PlaybackSource(Kind.ARTIST, 0, "B", ""), new PlaybackSource(Kind.ALBUM, 0, "Album", "2"))) {
            PlaybackSource.remember(prefs, song(2).mediaItem("original", source.metadata(10)));
            assertEquals(source, PlaybackSource.read(prefs, 10, song(2), null));
        }
    }

    @Test public void queueButtonHasItsOwnTouchTargetOnNarrowScreens() throws Exception {
        try (var host = Robolectric.buildActivity(Activity.class).setup();
             var covers = new CoverImages(MusicCloudApi.get(host.get()))) {
            var ui = views(host.get());
            AtomicInteger clicks = new AtomicInteger();
            var actions = (PlaybackScreen.Actions) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PlaybackScreen.Actions.class}, (proxy, method, args) -> {
                        if (method.getName().equals("queue")) clicks.incrementAndGet();
                        return null;
                    });
            var screen = new PlaybackScreen(ui, covers, actions);
            screen.song(song(42));
            screen.rhythmPreference(true, false);
            var strip = (ViewGroup) screen.mini.getChildAt(0);
            View queue = strip.getChildAt(3);
            for (int width : new int[]{320, 390, 418}) {
                layout(screen.mini, ui.dp(width - 20), ui.dp(64));
                assertEquals("播放列表", queue.getContentDescription());
                assertEquals(ui.dp(48), queue.getWidth());
                assertTrue(queue.getRight() <= strip.getWidth());
                assertTrue(queue.getLeft() >= strip.getChildAt(2).getRight());
                assertTrue(((View) get(screen, "miniTitle")).getWidth() >= ui.dp(72));
                queue.performClick();
            }
            assertEquals(3, clicks.get());
        }
    }

    @Test @SuppressWarnings("unchecked")
    public void locateLeavesOverlappingListAndWaitsForTheRightPlaylist() throws Exception {
        try (var host = Robolectric.buildActivity(Activity.class).setup();
             var covers = new CoverImages(MusicCloudApi.get(host.get()))) {
            Activity activity = host.get();
            var ui = views(activity);
            var main = new MainActivity();
            main.ui = ui;
            main.profile = MusicCloudApi.json("UserID", 5);
            main.prefs = activity.getSharedPreferences("location", Context.MODE_PRIVATE);
            var screen = new LibraryScreen(ui, covers, main, () -> {});
            set(main, "library", screen);
            set(main, "player", new NativePlayer(activity, () -> {}, () -> {}, () -> {}));
            var navigation = new BottomNavigationView(activity);
            navigation.getMenu().add(0, R.id.nav_library, 0, "曲库");
            navigation.getMenu().add(0, R.id.nav_favorites, 1, "喜欢");
            navigation.setOnItemSelectedListener(item -> {
                try { set(main, "tab", item.getItemId()); } catch (Exception e) { throw new AssertionError(e); }
                return true;
            });
            set(main, "navigation", navigation);
            var liked = (Map<Long, MusicCatalog.Song>) get(main, "liked");
            List<MusicCatalog.Song> songs = new ArrayList<>();
            for (int i = 1; i <= 128; i++) {
                songs.add(song(i));
                liked.put((long)i, song(i));
            }
            set(main, "songs", songs);
            set(main, "current", song(99));
            var favorite = new PlaybackSource(Kind.FAVORITES, 0, "", "99");
            PlaybackSource.remember(main.prefs, song(99).mediaItem("original", favorite.metadata(5)));
            main.locate();
            assertEquals(R.id.nav_favorites, navigation.getSelectedItemId());
            layout(screen.view, ui.dp(320), ui.dp(480));
            var recycler = (RecyclerView) get(screen, "list");
            assertNotNull(recycler.findViewHolderForAdapterPosition(98));
            assertTrue(recycler.findViewHolderForAdapterPosition(98).itemView.isSelected());

            var list = new PlaybackSource(Kind.PLAYLIST, 17, "歌单 A", "99");
            PlaybackSource.remember(main.prefs, song(99).mediaItem("original", list.metadata(5)));
            set(main, "playlist", new MusicCatalog.Playlist(18, "歌单 B"));
            set(main, "playlistSongs", songs);
            main.locate();
            assertEquals(R.id.nav_library, navigation.getSelectedItemId());
            assertEquals(17, ((MusicCatalog.Playlist) get(main, "playlist")).id());
            assertTrue((boolean) get(main, "playlistLoading"));
            assertNotNull(get(main, "location"));
            set(main, "playlistLoading", false);
            set(main, "playlistSongs", List.of(song(3), song(99), song(2)));
            render(main);
            assertNull(get(main, "location"));
            assertEquals(List.of(song(3), song(99), song(2)), screen.visibleSongs());
            // A second locate starts on the matching search row in the same playlist.
            set(main, "playlistSongs", songs);
            set(main, "query", "99");
            render(main);
            assertEquals(List.of(song(99)), screen.visibleSongs());
            main.locate();
            layout(screen.view, ui.dp(320), ui.dp(480));
            assertEquals("", get(main, "query"));
            assertEquals(songs, screen.visibleSongs());
            assertTrue(recycler.findViewHolderForAdapterPosition(98).itemView.isSelected());
            assertEquals(list, PlaybackSource.read(main.prefs, 5, song(99), null));
            assertNull(get(main, "pending"));
            set(main, "playlistSongs", List.of(song(3)));
            main.locate();
            assertEquals("Folder", get(main, "folder"));
            assertNull(get(main, "playlist"));
            assertEquals(LibraryScreen.Group.FOLDERS, get(main, "group"));
        }
    }

    private static NativeViews views(Activity activity) {
        activity.setTheme(R.style.MusicCloudTheme);
        return new NativeViews(activity, new ThemeColors(activity, ""), () -> false);
    }

    @Test @SuppressWarnings("unchecked")
    public void coldStartWaitsForPlaylistThenBuildsPausedQueueInDisplayOrder() throws Exception {
        try (var host = Robolectric.buildActivity(Activity.class).setup();
             var covers = new CoverImages(MusicCloudApi.get(host.get()))) {
            Activity activity = host.get();
            var main = new MainActivity();
            main.ui = views(activity);
            main.profile = MusicCloudApi.json("UserID", 5, "LastSongID", 1);
            main.prefs = activity.getSharedPreferences("cold", Context.MODE_PRIVATE);
            var source = new PlaybackSource(Kind.PLAYLIST, 21, "歌单 A", "");
            PlaybackSource.remember(main.prefs, song(2).mediaItem("high", source.metadata(5)));
            var screen = new LibraryScreen(main.ui, covers, main, () -> {});
            set(main, "library", screen);
            var player = new NativePlayer(activity, () -> {}, () -> {}, () -> {});
            set(main, "player", player);
            var byId = (Map<Long, MusicCatalog.Song>) get(main, "byId");
            for (int i = 1; i <= 5; i++) byId.put((long)i, song(i));
            set(main, "songs", List.of(song(1), song(2), song(3), song(4), song(5)));
            main.restorePlayback(null);
            assertNull(get(main, "pending"));
            assertTrue((boolean) get(main, "playlistLoading"));
            set(main, "playlistLoading", false);
            var queue = List.of(song(5), song(2), song(3));
            set(main, "playlistSongs", queue);
            render(main);
            Object selection = get(main, "pending");
            assertNotNull(selection);
            assertEquals(1, get(selection, "index"));
            assertEquals(false, get(selection, "play"));
            assertEquals(source, get(selection, "source"));
            assertEquals(queue, get(selection, "queue"));
            player.close();
            set(main, "pending", null);
            main.restorePlayback(song(3).mediaItem("original", source.metadata(5)));
            assertNull(get(main, "pending"));
            assertNull(get(main, "location"));
        }
    }

    private static void layout(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private static void render(MainActivity main) throws Exception {
        var method = MainActivity.class.getDeclaredMethod("renderLibrary", boolean.class);
        method.setAccessible(true);
        method.invoke(main, true);
    }

    private static Object get(Object object, String name) throws Exception {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private static void set(Object object, String name, Object value) throws Exception {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }
}
