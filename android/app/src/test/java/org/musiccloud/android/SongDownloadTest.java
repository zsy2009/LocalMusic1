package org.musiccloud.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import static android.net.NetworkCapabilities.*;
import android.os.Environment;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.widget.ListView;

import androidx.appcompat.app.AlertDialog;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

import static org.junit.Assert.*;
import static org.musiccloud.android.SongDownloadStore.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SongDownloadTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private static final Item TRACK = new Item(1, 1, "雨/夜", "乐队", "original", QUEUED, "", 0);
    private static final byte[] AUDIO = new byte[155555];
    private static final MediaType FLAC = MediaType.get("audio/flac");

    private void network(boolean wifi, boolean metered) {
        var manager = context.getSystemService(ConnectivityManager.class);
        var route = manager.getActiveNetwork();
        assertNotNull(route);
        NetworkCapabilities caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance();
        var shadow = shadowOf(caps);
        shadow.addTransportType(wifi ? TRANSPORT_WIFI : TRANSPORT_CELLULAR);
        shadow.addCapability(NET_CAPABILITY_VALIDATED);
        shadow.addCapability(NET_CAPABILITY_INTERNET);
        if (!metered) shadow.addCapability(NET_CAPABILITY_NOT_METERED);
        shadowOf(manager).setNetworkCapabilities(route, caps);
        for (var callback : shadowOf(manager).getNetworkCallbacks()) callback.onCapabilitiesChanged(route, caps);
    }

    private static MusicCatalog.Song song(long id) {
        return new MusicCatalog.Song(id, "歌曲 " + id, List.of("歌手"), "", "", "", 1000, false, false, 0);
    }

    @Test public void largeBatchesAreOrderedDeduplicatedAndSurviveRestart() {
        List<MusicCatalog.Song> songs = new ArrayList<>();
        for (int i = 10000; i >= 1; i--) songs.add(song(i));
        try (var store = new SongDownloadStore(context)) {
            assertEquals(10000, store.enqueue(12, songs, "lossless"));
            assertEquals(0, store.enqueue(12, songs, "lossless"));
            assertEquals(1, store.enqueue(12, List.of(song(1), song(1)), "standard"));
            assertEquals(10000, store.next(12).song());
        }
        try (var store = new SongDownloadStore(context)) {
            var rows = store.items(12);
            assertEquals(10001, rows.size());
            assertEquals(1, rows.get(9999).song());
            assertEquals("standard", rows.get(10000).quality());
            assertTrue(store.items(14).isEmpty());
            assertEquals(0, store.remove(14, rows.get(0).id()));
        }
    }

    @Test public void clearingOnlyCompletedRecordsKeepsFilesAndOtherAccounts() throws Exception {
        File file = File.createTempFile("song", ".flac", context.getCacheDir());
        Files.write(file.toPath(), AUDIO);
        try (var store = new SongDownloadStore(context)) {
            store.enqueue(10, List.of(song(1), song(2), song(3)), "high");
            store.enqueue(11, List.of(song(1)), "high");
            store.finish(11, store.next(11).id(), DONE, file.getPath(), AUDIO.length);
            store.finish(10, store.next(10).id(), DONE, file.getPath(), AUDIO.length);
            Item failed = store.next(10);
            store.finish(10, failed.id(), FAILED, "网络中断", 0);
            assertEquals(1, store.clearCompleted(10));
            assertEquals(0, store.clearCompleted(10));
            assertArrayEquals(AUDIO, Files.readAllBytes(file.toPath()));
            assertEquals(1, store.items(11).size());
            assertEquals(2, store.items(10).size());
            assertEquals(3, store.next(10).song());
            assertEquals(FAILED, store.items(10).get(1).state());
            assertEquals(1, store.retry(10, failed.id()));
            assertTrue(store.pending(10, failed.id()));
            assertEquals(1, store.remove(10, failed.id()));
            assertFalse(store.pending(10, failed.id()));
            store.finish(10, failed.id(), DONE, "late", 20);
            assertEquals(1, store.items(10).size());
        }
    }

    @Test public void retryDoesNotDuplicateAnAlreadyRequeuedTrack() {
        try (var store = new SongDownloadStore(context)) {
            var songs = List.of(song(4), song(5));
            store.enqueue(6, songs, "original");
            for (int i = 0; i < 2; i++) store.finish(6, store.next(6).id(), FAILED, "网络错误", 0);
            store.enqueue(6, List.of(song(5)), "original");
            assertEquals(1, store.retry(6, 0));
            assertEquals(0, store.retry(6, 0));
            assertEquals(2, store.items(6).stream().filter(item -> item.state() == QUEUED).count());
        }
    }

    @Test @Config(sdk = 26)
    public void upgradeLinksOnlyMatchingLegacyFiles() throws Exception {
        var saved = new SongDestination("").write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b,n) -> {});
        try (var old = new SongDownloadStore(context)) {
            old.enqueue(12, List.of(song(1), song(2)), "high");
            old.finish(12, old.next(12).id(), DONE, saved.path(), saved.bytes());
            old.finish(12, old.next(12).id(), DONE, saved.path() + ".missing", saved.bytes());
            old.getWritableDatabase().execSQL("DROP TABLE audio_files");
            old.getWritableDatabase().setVersion(1);
        }
        try (var store = new SongDownloadStore(context)) {
            assertEquals(2, store.items(12).size());
            assertEquals(saved.uri(), store.best(12, 1).uri());
            assertNull(store.best(12, 2));
        }
    }

    @Test public void localPlaybackUsesBestFileAcrossRestartsAndSeeks() throws Exception {
        File original = File.createTempFile("source", ".flac", context.getCacheDir());
        File low = File.createTempFile("medium", ".mp3", context.getCacheDir());
        Files.write(original.toPath(), new byte[]{11,22,33,44});
        Files.write(low.toPath(), new byte[]{55,66});
        try (var store = new SongDownloadStore(context)) {
            store.enqueue(10, List.of(song(5)), "original");
            store.completed(10, store.next(10), new SongDestination.Saved("a", 4, Uri.fromFile(original)), "original");
            store.enqueue(10, List.of(song(5)), "high");
            store.completed(10, store.next(10), new SongDestination.Saved("b", 2, Uri.fromFile(low)), "high");
            assertEquals(2, store.clearCompleted(10));
        }
        try (var store = new SongDownloadStore(context)) {
            assertNull(store.best(11, 5));
            assertEquals(java.util.Set.of(5L), store.cachedSongs(10));
            assertEquals(0, store.enqueue(10, List.of(song(5)), "original"));
            List<String> opened = new ArrayList<>();
            var source = new DownloadDataSource(context, store, new java.util.concurrent.atomic.AtomicLong(10),
                    () -> { throw new AssertionError("network requested"); }, (owner, uri, quality) -> opened.add(quality));
            var spec = new androidx.media3.datasource.DataSpec(PlaybackTransport.streamUri("5", "standard"));
            assertEquals(4, source.open(spec));
            source.close();
            assertEquals(2, source.open(spec.subrange(2)));
            byte[] result = new byte[2];
            assertEquals(2, source.read(result, 0, 2));
            assertArrayEquals(new byte[]{33,44}, result);
            source.close();
            assertEquals(List.of("original", "original"), opened);
            Files.write(original.toPath(), new byte[]{1});
            assertEquals("high", store.best(10, 5).quality());
            assertTrue(low.delete());
            assertTrue(store.cachedSongs(10).isEmpty());
            var fallback = new DownloadDataSource(context, store, new java.util.concurrent.atomic.AtomicLong(10),
                    () -> new androidx.media3.datasource.ByteArrayDataSource(new byte[]{7,8,9}),
                    (owner, uri, quality) -> assertNull(quality));
            assertEquals(3, fallback.open(spec));
            fallback.close();
            assertEquals(1, store.enqueue(10, List.of(song(5)), "original"));
        }
    }

    @Test public void sdMusicUsesSelectedVolumeWithoutChangingCoverLocation() throws Exception {
        var manager = shadowOf(context.getSystemService(android.os.storage.StorageManager.class));
        manager.resetStorageVolumeList();
        var volume = new org.robolectric.shadows.StorageVolumeBuilder("public:1", context.getCacheDir(),
                "SD", android.os.Process.myUserHandle(), Environment.MEDIA_MOUNTED)
                .setFsUuid("ABCD-1234").setIsRemovable(true).setIsPrimary(false).setIsEmulated(false).build();
        manager.addStorageVolume(volume);
        assertEquals(List.of("abcd-1234"), SongDestination.cards(context));
        var card = SongDestination.card("abcd-1234");
        var covers = new CoverCache(context);
        card.save(context, 42);
        assertEquals(card, SongDestination.read(context, 42));
        assertFalse(SongDestination.read(context, 43).isCard());
        assertFalse(covers.usesCard());
        assertEquals("外置 SD 卡", card.device());
        var resolver = registerDownloads();
        resolver.collection = MediaStore.Downloads.getContentUri("abcd-1234");
        var saved = card.write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b,n) -> {});
        assertEquals("Download/MusicCloudDL/", resolver.created.getAsString(MediaStore.MediaColumns.RELATIVE_PATH));
        assertTrue(resolver.published);
        assertTrue(SongDestination.deleteAudio(context, saved.uri()));
        manager.resetStorageVolumeList();
        assertFalse(card.available(context));
        assertThrows(FileNotFoundException.class, () -> card.write(context, TRACK,
                ResponseBody.create(AUDIO, FLAC), (b,n) -> {}));
        assertEquals(1, resolver.writes);
        assertEquals(card, SongDestination.read(context, 42));
    }

    @Test public void missingCardLeavesQueuePendingWithoutRequestingAudio() throws Exception {
        network(true, false);
        login(19);
        var store = SongDownloadStore.get(context);
        SongDestination.card("ffff-0000").save(context, 19);
        store.enqueue(19, List.of(song(5)), "original");
        var controller = Robolectric.buildService(SongDownloadService.class).create();
        try {
            controller.get().onStartCommand(new Intent().putExtra("user", 19L), 0, 1);
            await(() -> String.valueOf(org.robolectric.shadows.ShadowToast.getTextOfLatestToast()).contains("外置 SD 卡"));
            assertEquals(5, store.next(19).song());
            assertTrue(store.cachedSongs(19).isEmpty());
        } finally { controller.destroy(); }
    }

    @Test public void foldersAreAccountScopedAndNamesSafe() {
        var original = SongDestination.read(context, 1);
        assertEquals("下载/MusicCloudDL", original.label());
        assertFalse(original.needsStoragePermission());
        var tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents","primary:Music/自选");
        new SongDestination(tree.toString()).save(context, 1);
        assertEquals("内部存储/Music/自选", SongDestination.read(context, 1).label());
        assertEquals(original, SongDestination.read(context, 2));
        original.save(context, 1);
        assertEquals(original, SongDestination.read(context, 1));
        String longName = SongDestination.filename("../\n\\?:*" + "🎧".repeat(300), "歌手", "audio/mp4");
        assertFalse(longName.matches("(?s).*[\\\\/:*?\\n].*"));
        assertFalse(longName.startsWith("."));
        assertTrue(longName.endsWith(".m4a"));
        assertTrue(longName.getBytes(StandardCharsets.UTF_8).length < 240);
        assertTrue(SongDestination.filename("abc", "xyz", "audio/mpeg").endsWith(".mp3"));
    }

    @Test @Config(sdk = 26)
    public void legacyStorageAvoidsOverwriteAndRemovesIncompleteFiles() throws Exception {
        var folder = new SongDestination("");
        assertTrue(folder.needsStoragePermission());
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MusicCloudDL");
        var first = folder.write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b, n) -> {});
        var second = folder.write(context, TRACK, ResponseBody.create(new byte[]{1,2,3}, FLAC), (b, n) -> {});
        assertNotEquals(first.path(), second.path());
        File song = new File(dir, new File(first.path()).getName());
        assertArrayEquals(AUDIO, Files.readAllBytes(song.toPath()));
        assertThrows(IOException.class, () -> folder.write(context, TRACK,
                ResponseBody.create(new Buffer().write(AUDIO), FLAC, AUDIO.length + 1), (b,n) -> {}));
        assertEquals(2, dir.listFiles().length);
    }

    @Test public void publicDownloadsArePublishedOnlyAfterSuccessfulWrite() throws Exception {
        var resolver = registerDownloads();
        var folder = new SongDestination("");
        List<Long> progress = new ArrayList<>();
        Arrays.fill(AUDIO, (byte) 45);
        var saved = folder.write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b, n) -> progress.add(b));
        assertTrue(resolver.published);
        assertEquals("Download/MusicCloudDL/", resolver.created.getAsString(MediaStore.MediaColumns.RELATIVE_PATH));
        assertEquals(1, (int) resolver.created.getAsInteger(MediaStore.MediaColumns.IS_PENDING));
        assertEquals("下载/MusicCloudDL/雨_夜 - 乐队 (1).flac", saved.path());
        assertEquals(AUDIO.length, saved.bytes());
        try (var store = new SongDownloadStore(context)) {
            store.enqueue(7, List.of(song(1)), "original");
            store.completed(7, store.next(7), saved, "original");
            var source = new DownloadDataSource(context, store, new java.util.concurrent.atomic.AtomicLong(7),
                    () -> { throw new AssertionError("unexpected network"); },
                    (owner, uri, quality) -> assertEquals("original", quality));
            assertEquals(AUDIO.length, source.open(new androidx.media3.datasource.DataSpec(
                    PlaybackTransport.streamUri("1", "standard"))));
            byte[] first = new byte[1];
            assertEquals(1, source.read(first, 0, 1));
            assertEquals(45, first[0]);
            source.close();
        }
        assertArrayEquals(AUDIO, Files.readAllBytes(resolver.file.toPath()));
        assertEquals(Long.valueOf(AUDIO.length), progress.get(progress.size() - 1));
        assertThrows(InterruptedIOException.class, () -> folder.write(context, TRACK,
                ResponseBody.create(AUDIO, FLAC), (b, n) -> { if (b > 0) throw new InterruptedIOException(); }));
        assertFalse(resolver.file.exists());
        assertFalse(resolver.published);
        assertThrows(IOException.class, () -> folder.write(context, TRACK,
                ResponseBody.create(AUDIO, MediaType.get("text/html")), (b, n) -> {}));
    }

    @Test public void cleanupRequiresMatchingAccountAndUnchangedFile() throws Exception {
        var resolver = registerDownloads();
        var saved = new SongDestination("").write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b,n) -> {});
        try (var store = new SongDownloadStore(context)) {
            store.enqueue(4, List.of(song(1)), "original");
            store.completed(4, store.next(4), saved, "original");
            assertEquals(AUDIO.length, store.usage(4, 0).bytes());
            assertEquals(0, store.usage(5, 0).bytes());
            var file = store.usage(4, 1).files().get(0);
            assertFalse(store.deleteFile(5, file));
            Files.write(resolver.file.toPath(), new byte[]{1,2});
            assertFalse(store.deleteFile(4, file));
            assertTrue(resolver.file.exists());
            assertEquals(1, store.usage(4, 0).unavailable());
            Files.write(resolver.file.toPath(), AUDIO);
            assertTrue(store.deleteFile(4, file));
            assertFalse(resolver.file.exists());
            assertTrue(store.items(4).isEmpty());
            assertNull(store.best(4, 1));
            assertFalse(store.deleteFile(4, file));
        }
    }

    @Test @Config(sdk = 26)
    public void storagePickerConfirmsAndOnlyDeletesSelectedDownloads() throws Exception {
        shadowOf((android.app.Application) context).grantPermissions(context.getPackageName() + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
        assign(UpdateDownloadService.class, null, "progress", new UpdateDownloadService.Progress(null, 0));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            var owner = login(55);
            assign(MainActivity.class, activity, "account", owner);
            activity.profile = MusicCloudApi.json("UserID", 55);
            var store = SongDownloadStore.get(context);
            var folder = new SongDestination("");
            var large = folder.write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b,n) -> {});
            var small = folder.write(context, TRACK, ResponseBody.create(new byte[]{1,2}, FLAC), (b,n) -> {});
            var unrelated = folder.write(context, TRACK, ResponseBody.create(new byte[]{3,4}, FLAC), (b,n) -> {});
            store.enqueue(55, List.of(song(1)), "original");
            store.completed(55, store.next(55), large, "original");
            store.enqueue(55, List.of(song(1)), "high");
            store.completed(55, store.next(55), small, "high");
            store.clearCompleted(55);
            activity.downloads.storage();
            var overview = (AlertDialog) ShadowDialog.getLatestDialog();
            ArrayList<android.view.View> matches = new ArrayList<>();
            await(() -> {
                matches.clear();
                overview.getWindow().getDecorView().findViewsWithText(matches, "本地音乐 · 2 个",
                        android.view.View.FIND_VIEWS_WITH_TEXT);
                return !matches.isEmpty();
            });
            matches.get(0).performClick();
            var picker = (AlertDialog) ShadowDialog.getLatestDialog();
            var list = picker.getListView();
            var delete = picker.getButton(AlertDialog.BUTTON_POSITIVE);
            assertFalse(delete.isEnabled());
            picker.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            assertEquals(2, list.getCheckedItemCount());
            list.performItemClick(list.getChildAt(1), 1, 1);
            assertEquals(1, list.getCheckedItemCount());
            delete.performClick();
            ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            assertEquals(2, store.usage(55, 0).files().size());
            delete.performClick();
            ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            await(() -> store.usage(55, 0).bytes() == 2);
            assertFalse(new File(large.uri().getPath()).exists());
            assertTrue(new File(unrelated.uri().getPath()).exists());
            assertEquals("high", store.best(55, 1).quality());
            assign(MainActivity.class, activity, "account", null);
        } finally {
            assign(UpdateDownloadService.class, null, "progress", null);
        }
    }

    private TestDownloads registerDownloads() {
        var resolver = new TestDownloads();
        ProviderInfo info = new ProviderInfo();
        info.authority = "media";
        resolver.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal("media", resolver);
        return resolver;
    }

    private static void assign(Class<?> type, Object target, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private MusicCloudApi.Account login(long id) throws Exception {
        var api = MusicCloudApi.get(context);
        var token = MusicCloudApi.class.getDeclaredMethod("tokens", JSONObject.class);
        token.setAccessible(true);
        var credentials = token.invoke(null, MusicCloudApi.json("access_token", "test", "refresh_token", "test"));
        var constructor = MusicCloudApi.Account.class.getDeclaredConstructor(credentials.getClass());
        constructor.setAccessible(true);
        var account = constructor.newInstance(credentials);
        account.userId = id;
        assign(MusicCloudApi.class, api, "account", account);
        return account;
    }

    private static void await(BooleanSupplier done) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS);
        }
        assertTrue(done.getAsBoolean());
    }

    private static Response audioResponse(byte[] bytes, String tag, String range) {
        var builder = new Response.Builder().request(new okhttp3.Request.Builder().url("https://example.org/").build())
                .protocol(Protocol.HTTP_1_1).code(range == null ? 200 : 206).message("test")
                .body(ResponseBody.create(bytes, FLAC)).header("ETag", tag);
        if (range != null) builder.header("Content-Range", range);
        return builder.build();
    }

    private static final String TAG = "\"source-a\"";

    private long interruptPart(SongPartial part, byte[] source) {
        long[] prefix = {0};
        assertThrows(InterruptedIOException.class, () -> part.receive((offset, tag) ->
                audioResponse(source, TAG, null), "original", (count, total) -> {
            if (count > 0) { prefix[0] = count; throw new InterruptedIOException(); }
        }));
        assertTrue(prefix[0] > 0 && prefix[0] < source.length);
        return prefix[0];
    }

    @Test public void resumeAfterRestartAsksForExactRemainingRange() throws Exception {
        byte[] source = new byte[160001];
        new java.util.Random(55).nextBytes(source);
        long prefix = interruptPart(new SongPartial(context, 1, 42), source);
        var next = new SongPartial(context, 1, 42);
        assertEquals(source.length - prefix, next.remaining(-1));
        assertEquals(-1, new SongPartial(context, 2, 42).remaining(-1));
        next.receive((offset, tag) -> {
            assertEquals(prefix, offset);
            assertEquals(TAG, tag);
            return audioResponse(Arrays.copyOfRange(source, (int) offset, source.length), tag,
                    "bytes " + offset + "-" + (source.length - 1) + "/" + source.length);
        }, "original", (b,n) -> {});
        try (var result = next.body()) { assertArrayEquals(source, result.bytes()); }
        next.clear();
        assertEquals(-1, next.remaining(-1));
    }

    @Test public void changedValidatorInvalidRangeAndIgnoredRangeNeverMixBytes() throws Exception {
        for (int i = 0; i < 4; i++) {
            int mode = i;
            var part = new SongPartial(context, 1, 700 + i);
            interruptPart(part, new byte[160001]);
            byte[] changed = new byte[160001];
            Arrays.fill(changed, (byte) 83);
            part.receive((offset, tag) -> {
                if (offset == 0 || mode == 0) return audioResponse(changed, "\"source-b\"", null);
                if (mode == 1) throw new MusicCloudApi.HttpError(416, "");
                return audioResponse(Arrays.copyOfRange(changed, (int) offset, changed.length),
                        mode == 2 ? "\"source-b\"" : TAG, "bytes " + (mode == 3 ? 0 : offset) + "-160000/160001");
            }, "original", (b,n) -> {});
            try (var result = part.body()) { assertArrayEquals(changed, result.bytes()); }
            part.clear();
        }
    }

    @Test public void networkModesAreAccountScopedAndTreatMeteredWifiAsPaid() {
        network(true, true);
        var route = DownloadNetwork.current(context);
        assertEquals(DownloadNetwork.WIFI, DownloadNetwork.read(context, 1));
        assertFalse(route.allowed(DownloadNetwork.WIFI, true));
        assertFalse(route.allowed(DownloadNetwork.ASK, false));
        assertTrue(route.allowed(DownloadNetwork.ASK, true));
        assertTrue(route.allowed(DownloadNetwork.ANY, false));
        DownloadNetwork.ANY.save(context, 1);
        assertEquals(DownloadNetwork.WIFI, DownloadNetwork.read(context, 2));
        assertFalse(DownloadNetwork.classify(null, null).allowed(DownloadNetwork.ANY, true));
        network(false, true);
        assertFalse(DownloadNetwork.current(context).allowed(DownloadNetwork.WIFI, false));
        network(true, false);
        assertTrue(DownloadNetwork.current(context).allowed(DownloadNetwork.WIFI, false));
        var catalog = MusicCatalog.songs(new org.json.JSONArray().put(MusicCloudApi.json(
                "SongID", 1, "Bitrate", 320000, "Duration", 180)));
        assertEquals(7200000L, catalog.get(0).estimatedBytes());
        assertEquals(0, song(7).estimatedBytes());
    }

    @Test public void oneTimeGrantExcludesNewJobsAndWifiResumesWithoutManualPause() throws Exception {
        network(false, true);
        registerDownloads();
        login(24);
        DownloadNetwork.ASK.save(context, 24);
        var store = SongDownloadStore.get(context);
        store.enqueue(24, List.of(song(1)), "original");
        long id = store.next(24).id();
        store.enqueue(24, List.of(song(2)), "original");
        var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.add(chain.request().url().encodedPath());
            return audioResponse(AUDIO, TAG, null).newBuilder().request(chain.request()).build();
        }).build();
        assign(MusicCloudApi.class, MusicCloudApi.get(context), "client", client);
        var controller = Robolectric.buildService(SongDownloadService.class).create();
        try {
            var intent = new Intent().putExtra("user", 24L);
            controller.get().onStartCommand(intent, 0, 1);
            await(() -> SongDownloadService.needsConsent(24));
            assertTrue(requests.isEmpty());
            controller.get().onStartCommand(intent.putExtra("once", new long[]{id}), 0, 2);
            await(() -> !store.pending(24, id) && SongDownloadService.needsConsent(24));
            assertEquals(List.of("/api/stream/1"), requests);
            network(true, false);
            await(() -> store.next(24) == null);
            assertEquals(List.of("/api/stream/1", "/api/stream/2"), requests);
        } finally { controller.destroy(); }
    }

    @Test public void wifiLossStopsActiveRequestThenResumesWithRangeAndIfRange() throws Exception {
        network(true, false);
        var downloads = registerDownloads();
        login(42);
        var store = SongDownloadStore.get(context);
        store.enqueue(42, List.of(song(2)), "original");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        byte[] audio = new byte[150000];
        new java.util.Random(91).nextBytes(audio);
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.add(chain.request());
            if (requests.size() == 1) {
                var source = new okio.ForwardingSource(new Buffer().write(audio)) {
                    boolean first = true;
                    @Override public long read(Buffer sink, long count) throws IOException {
                        if (first) { first = false; return super.read(sink, Math.min(4096, count)); }
                        started.countDown();
                        try { release.await(8, TimeUnit.SECONDS); }
                        catch (InterruptedException ignored) { throw new InterruptedIOException(); }
                        if (chain.call().isCanceled()) throw new InterruptedIOException();
                        return super.read(sink, count);
                    }
                };
                return audioResponse(audio, TAG, null).newBuilder().request(chain.request())
                        .body(ResponseBody.create(okio.Okio.buffer(source), FLAC, audio.length)).build();
            }
            return audioResponse(Arrays.copyOfRange(audio, 4096, audio.length), TAG, "bytes 4096-149999/150000")
                    .newBuilder().request(chain.request()).build();
        }).build();
        assign(MusicCloudApi.class, MusicCloudApi.get(context), "client", client);
        var controller = Robolectric.buildService(SongDownloadService.class).create();
        try {
            controller.get().onStartCommand(new Intent().putExtra("user", 42L), 0, 1);
            assertTrue(started.await(6, TimeUnit.SECONDS));
            network(false, true);
            release.countDown();
            await(() -> !SongDownloadService.waiting(42).isEmpty());
            assertEquals(1, requests.size());
            assertEquals(0, downloads.writes);
            assertNotNull(store.next(42));
            network(true, false);
            await(() -> store.next(42) == null);
            assertEquals(2, requests.size());
            assertEquals("bytes=4096-" + Long.MAX_VALUE, requests.get(1).header("Range"));
            assertEquals(TAG, requests.get(1).header("If-Range"));
            assertArrayEquals(audio, Files.readAllBytes(downloads.file.toPath()));
        } finally {
            release.countDown();
            controller.destroy();
        }
    }

    @Test public void foregroundServiceUsesTheRequestedQualityAndContinuesAfterMissingTrack() throws Exception {
        var downloads = registerDownloads();
        var api = MusicCloudApi.get(context);
        network(true, false);
        login(91);
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            var request = chain.request();
            requests.add(request.url().encodedPath() + "/" + request.url().queryParameter("quality"));
            int code = request.url().encodedPath().endsWith("/2") ? 404 : 200;
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                    .message("test").body(ResponseBody.create(AUDIO, FLAC)).build();
        }).build();
        assign(MusicCloudApi.class, api, "client", client);
        var store = SongDownloadStore.get(context);
        store.enqueue(91, List.of(song(3), song(2), song(1)), "lossless");
        store.enqueue(92, List.of(song(4)), "original");
        var controller = Robolectric.buildService(SongDownloadService.class).create();
        try {
            controller.get().onStartCommand(new Intent().putExtra("user", 91L), 0, 1);
            await(() -> store.next(91) == null);
            assertEquals(List.of("/api/stream/3/lossless", "/api/stream/2/lossless", "/api/stream/1/lossless"), requests);
            assertEquals(4, store.next(92).song());
            assertEquals(FAILED, store.items(91).get(0).state());
            assertEquals(2, store.clearCompleted(91));
            assertEquals("lossless", store.best(91, 1).quality());
            assertArrayEquals(AUDIO, Files.readAllBytes(downloads.file.toPath()));
        } finally {
            controller.destroy();
        }
    }

    @Test public void pauseDuringNetworkReadKeepsQueueAndResumeDoesNotDuplicateFiles() throws Exception {
        var downloads = registerDownloads();
        var api = MusicCloudApi.get(context);
        network(true, false);
        login(62);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            entered.countDown();
            try {
                if (!complete.await(6, TimeUnit.SECONDS)) throw new IOException("timeout");
            } catch (InterruptedException stop) { throw new InterruptedIOException(); }
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("test").body(ResponseBody.create(AUDIO, FLAC)).build();
        }).build();
        assign(MusicCloudApi.class, api, "client", client);
        var store = SongDownloadStore.get(context);
        store.enqueue(62, List.of(song(7), song(8)), "original");
        Intent start = new Intent().putExtra("user", 62L);
        var first = Robolectric.buildService(SongDownloadService.class).create();
        try {
            first.get().onStartCommand(start, 0, 1);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            SongDownloadService.pause(context);
            complete.countDown();
            await(() -> SongDownloadService.transfer(62) == null);
            network(false, true);
            network(true, false);
            assertFalse(SongDownloadService.active(62));
            assertNull(downloads.file);
            assertEquals(7, store.next(62).song());
        } finally {
            complete.countDown();
            first.destroy();
        }
        var second = Robolectric.buildService(SongDownloadService.class).create();
        try {
            second.get().onStartCommand(start, 0, 1);
            await(() -> store.next(62) == null);
            assertEquals(2, store.clearCompleted(62));
            assertEquals(2, downloads.writes);
        } finally { second.destroy(); }
    }

    @Test @SuppressWarnings({"unchecked", "rawtypes"})
    public void downloadedBadgeClearsWhenRowIsReused() throws Exception {
        assign(UpdateDownloadService.class, null, "progress", new UpdateDownloadService.Progress(null, 0));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            var library = new LibraryScreen(activity.ui, activity.covers, activity, () -> {});
            library.show("歌曲", "", LibraryScreen.Group.SONGS, false, false, false, false, false,
                    List.of(LibraryScreen.Row.song(song(1), false, false, 0),
                            LibraryScreen.Row.song(song(2), false, false, 0)), "", false, false, true);
            library.downloadChanged(1, true);
            var field = LibraryScreen.class.getDeclaredField("adapter");
            field.setAccessible(true);
            var adapter = (androidx.recyclerview.widget.RecyclerView.Adapter) field.get(library);
            var holder = adapter.createViewHolder(new android.widget.FrameLayout(activity), 0);
            adapter.onBindViewHolder(holder, 0);
            var labels = (android.view.ViewGroup) ((android.view.ViewGroup) holder.itemView).getChildAt(1);
            var subtitle = (android.widget.TextView) labels.getChildAt(1);
            assertNotNull(subtitle.getCompoundDrawablesRelative()[0]);
            assertTrue(subtitle.getContentDescription().toString().contains("已下载"));
            adapter.onBindViewHolder(holder, 1);
            assertNull(subtitle.getCompoundDrawablesRelative()[0]);
            assertNull(subtitle.getContentDescription());
        } finally {
            assign(UpdateDownloadService.class, null, "progress", null);
        }
    }

    @Test public void cancelRemovesOnlyThatPartialAndNoValidatorStartsOver() throws Exception {
        var store = SongDownloadStore.get(context);
        store.enqueue(4, List.of(song(1), song(2)), "original");
        var items = store.items(4);
        var first = new SongPartial(context, 4, items.get(0).id());
        var second = new SongPartial(context, 4, items.get(1).id());
        interruptPart(first, AUDIO);
        interruptPart(second, AUDIO);
        assertEquals(1, store.remove(4, items.get(0).id()));
        assertEquals(-1, first.remaining(-1));
        assertTrue(second.remaining(-1) > 0);
        second.clear();
        assertThrows(InterruptedIOException.class, () -> second.receive((o,t) ->
                audioResponse(AUDIO, "W/" + TAG, null), "original", (count,total) -> {
            if (count > 0) throw new InterruptedIOException();
        }));
        second.receive((offset, tag) -> {
            assertEquals(0, offset);
            return audioResponse(AUDIO, TAG, null);
        }, "original", (b,n) -> {});
        second.clear();
    }

    @Test public void meteredDialogOnlyGrantsTheDisplayedQueue() throws Exception {
        assign(UpdateDownloadService.class, null, "progress", new UpdateDownloadService.Progress(null, 0));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            var owner = login(67);
            assign(MainActivity.class, activity, "account", owner);
            activity.profile = MusicCloudApi.json("UserID", 67);
            DownloadNetwork.ASK.save(context, 67);
            network(false, true);
            var store = SongDownloadStore.get(context);
            store.enqueue(67, List.of(song(1)), "original");
            long id = store.next(67).id();
            var previous = ShadowDialog.getLatestDialog();
            activity.downloads.askForQueue(67);
            await(() -> ShadowDialog.getLatestDialog() != previous);
            var prompt = (AlertDialog) ShadowDialog.getLatestDialog();
            assertEquals("本次允许", prompt.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            assertEquals("等待 Wi-Fi", prompt.getButton(AlertDialog.BUTTON_NEGATIVE).getText().toString());
            store.enqueue(67, List.of(song(2)), "original");
            prompt.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            Intent intent = shadowOf((android.app.Application) context).getNextStartedService();
            assertNotNull(intent);
            assertArrayEquals(new long[]{id}, intent.getLongArrayExtra("once"));
            assertEquals(DownloadNetwork.ASK, DownloadNetwork.read(context, 67));
            assign(MainActivity.class, activity, "account", null);
        } finally { assign(UpdateDownloadService.class, null, "progress", null); }
    }

    @Test @Config(qualifiers = "w320dp-h480dp-hdpi")
    public void managementDialogShowsAllStatesAndConfirmsHistoryOnlyClear() throws Exception {
        // Prevent the launch-time app updater from contacting the network.
        assign(UpdateDownloadService.class, null, "progress", new UpdateDownloadService.Progress(null, 0));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            var owner = login(55);
            assign(MainActivity.class, activity, "account", owner);
            activity.profile = MusicCloudApi.json("UserID", 55);
            var store = SongDownloadStore.get(context);
            boolean[] accepted = {false};
            activity.downloads.confirm(List.of(song(1), song(2), song(3)), "high", () -> accepted[0] = true);
            assertTrue(store.items(55).isEmpty());
            ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            await(() -> accepted[0]);
            assertEquals("high", store.next(55).quality());
            store.finish(55, store.next(55).id(), DONE, "file.mp3", 123);
            store.finish(55, store.next(55).id(), FAILED, "网络错误", 0);
            activity.downloads.open();
            var dialog = (AlertDialog) ShadowDialog.getLatestDialog();
            var clear = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            await(clear::isEnabled);
            ListView rows = findList(dialog.getWindow().getDecorView());
            assertNotNull(rows);
            assertEquals(3, rows.getCount());
            assertTrue("List must fit a small screen", rows.getHeight() > 0);
            ArrayList<android.view.View> matches = new ArrayList<>();
            dialog.getWindow().getDecorView().findViewsWithText(matches, "继续下载", android.view.View.FIND_VIEWS_WITH_TEXT);
            assertEquals("A stopped queue must offer resume on first open", 1, matches.size());
            clear.performClick();
            assertEquals(3, store.items(55).size());
            ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            await(() -> rows.getCount() == 2);
            assertEquals(2, store.items(55).size());
            dialog.dismiss();
            assign(MainActivity.class, activity, "account", null);
        } finally {
            assign(UpdateDownloadService.class, null, "progress", null);
        }
    }

    private static ListView findList(android.view.View view) {
        if (view instanceof ListView list) return list;
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                ListView list = findList(group.getChildAt(i));
                if (list != null) return list;
            }
        }
        return null;
    }

    @Test public void pickedTreeReceivesTheFileAndCancellationDeletesOnlyThePartialCopy() throws Exception {
        TestFolder storage = new TestFolder();
        ProviderInfo info = new ProviderInfo();
        info.authority = "org.musiccloud.test.documents";
        info.grantUriPermissions = info.exported = true;
        info.readPermission = info.writePermission = "android.permission.MANAGE_DOCUMENTS";
        storage.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, storage);
        var tree = DocumentsContract.buildTreeDocumentUri(info.authority, "primary:Music/Test");
        var destination = new SongDestination(tree.toString());
        var saved = destination.write(context, TRACK, ResponseBody.create(AUDIO, FLAC), (b,n) -> {});
        assertEquals("内部存储/Music/Test/雨_夜 - 乐队.flac", saved.path());
        File completed = storage.file;
        assertThrows(InterruptedIOException.class, () -> destination.write(context, TRACK,
                ResponseBody.create(AUDIO, FLAC), (b,n) -> { throw new InterruptedIOException(); }));
        assertFalse(storage.file.exists());
        assertArrayEquals(AUDIO, Files.readAllBytes(completed.toPath()));
        storage.file = completed;
        assertEquals("audio/flac", context.getContentResolver().getType(saved.uri()));
        assertEquals(storage.name, SongDestination.displayName(context, saved.uri()));
        try (var store = new SongDownloadStore(context)) {
            store.enqueue(7, List.of(song(1)), "original");
            store.completed(7, store.next(7), saved, "original");
            assertTrue(store.deleteFile(7, store.usage(7, 0).files().get(0)));
            assertFalse(completed.exists());
        }
    }

    public static final class TestFolder extends android.provider.DocumentsProvider {
        File file;
        String name;
        @Override public boolean onCreate() { return true; }
        @Override public String getDocumentType(String documentId) { return "audio/flac"; }
        @Override public boolean isChildDocument(String parent, String child) { return child.startsWith(parent + "/"); }
        @Override public String createDocument(String directory, String mime, String label) {
            assertEquals("primary:Music/Test", directory);
            assertEquals("audio/flac", mime);
            name = label;
            try { file = File.createTempFile("custom-", ".flac", getContext().getCacheDir()); }
            catch (IOException error) { throw new AssertionError(error); }
            return directory + "/" + file.getName();
        }
        @Override public ParcelFileDescriptor openDocument(String id, String mode, android.os.CancellationSignal signal)
                throws FileNotFoundException {
            return ParcelFileDescriptor.open(file, mode.equals("r") ? ParcelFileDescriptor.MODE_READ_ONLY : ParcelFileDescriptor.MODE_WRITE_ONLY);
        }
        @Override public void deleteDocument(String id) { assertTrue(file.delete()); }
        @Override public Cursor queryDocument(String id, String[] projection) {
            MatrixCursor cursor = new MatrixCursor(projection);
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : projection) row.add(switch (column) {
                case "_display_name" -> name;
                case "mime_type" -> "audio/flac";
                case "document_id" -> id;
                case "flags" -> DocumentsContract.Document.FLAG_SUPPORTS_DELETE;
                default -> null;
            });
            return cursor;
        }
        @Override public Cursor queryRoots(String[] columns) { return null; }
        @Override public Cursor queryChildDocuments(String id, String[] columns, String order) { return null; }
    }

    public static final class TestDownloads extends ContentProvider {
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        ContentValues created;
        int writes;
        boolean published;
        File file;
        @Override public boolean onCreate() { return true; }
        @Override public Uri insert(Uri uri, ContentValues values) {
            assertEquals(collection, uri);
            writes++;
            created = new ContentValues(values);
            published = false;
            try { file = File.createTempFile("download-", ".flac", getContext().getCacheDir()); }
            catch (IOException error) { throw new AssertionError(error); }
            return Uri.withAppendedPath(uri, "1");
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(file, mode.equals("r") ? ParcelFileDescriptor.MODE_READ_ONLY : ParcelFileDescriptor.MODE_WRITE_ONLY);
        }
        @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
            MatrixCursor cursor = new MatrixCursor(columns);
            cursor.addRow(new Object[]{"雨_夜 - 乐队 (1).flac"});
            return cursor;
        }
        @Override public String getType(Uri uri) { return "audio/flac"; }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
            published = values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0;
            return 1;
        }
        @Override public int delete(Uri uri, String where, String[] args) { return file.delete() ? 1 : 0; }
    }
}
