package org.musiccloud.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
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
        assertArrayEquals(AUDIO, Files.readAllBytes(resolver.file.toPath()));
        assertEquals(Long.valueOf(AUDIO.length), progress.get(progress.size() - 1));
        assertThrows(InterruptedIOException.class, () -> folder.write(context, TRACK,
                ResponseBody.create(AUDIO, FLAC), (b, n) -> { if (b > 0) throw new InterruptedIOException(); }));
        assertFalse(resolver.file.exists());
        assertFalse(resolver.published);
        assertThrows(IOException.class, () -> folder.write(context, TRACK,
                ResponseBody.create(AUDIO, MediaType.get("text/html")), (b, n) -> {}));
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

    @Test public void foregroundServiceUsesTheRequestedQualityAndContinuesAfterMissingTrack() throws Exception {
        var downloads = registerDownloads();
        var api = MusicCloudApi.get(context);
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
            assertArrayEquals(AUDIO, Files.readAllBytes(downloads.file.toPath()));
        } finally {
            controller.destroy();
        }
    }

    @Test public void pauseDuringNetworkReadKeepsQueueAndResumeDoesNotDuplicateFiles() throws Exception {
        var downloads = registerDownloads();
        var api = MusicCloudApi.get(context);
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
    }

    public static final class TestFolder extends android.provider.DocumentsProvider {
        File file;
        String name;
        @Override public boolean onCreate() { return true; }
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
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY);
        }
        @Override public void deleteDocument(String id) { assertTrue(file.delete()); }
        @Override public Cursor queryDocument(String id, String[] projection) {
            MatrixCursor cursor = new MatrixCursor(projection);
            cursor.addRow(new Object[]{name});
            return cursor;
        }
        @Override public Cursor queryRoots(String[] columns) { return null; }
        @Override public Cursor queryChildDocuments(String id, String[] columns, String order) { return null; }
    }

    public static final class TestDownloads extends ContentProvider {
        ContentValues created;
        int writes;
        boolean published;
        File file;
        @Override public boolean onCreate() { return true; }
        @Override public Uri insert(Uri uri, ContentValues values) {
            assertEquals(MediaStore.Downloads.EXTERNAL_CONTENT_URI, uri);
            writes++;
            created = new ContentValues(values);
            published = false;
            try { file = File.createTempFile("download-", ".flac", getContext().getCacheDir()); }
            catch (IOException error) { throw new AssertionError(error); }
            return Uri.withAppendedPath(uri, "1");
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY);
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
