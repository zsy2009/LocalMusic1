package org.musiccloud.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** The queue survives process death. An interrupted transfer stays queued until resumed. */
final class SongDownloadStore extends SQLiteOpenHelper {
    static final int QUEUED = 0, FAILED = 1, DONE = 2;
    record Item(long id, long song, String title, String artist, String quality, int state, String detail, long bytes) { }
    private static SongDownloadStore instance;
    private final AtomicLong revision = new AtomicLong();

    static synchronized SongDownloadStore get(Context context) {
        Context app = context.getApplicationContext();
        if (instance == null || instance.context != app) instance = new SongDownloadStore(app);
        return instance;
    }

    private final Context context;
    interface CacheListener { void changed(long owner, long song, boolean cached); }
    volatile CacheListener onCacheChange;

    SongDownloadStore(Context context) {
        super(context, "song-downloads.db", null, 3);
        this.context = context.getApplicationContext();
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE downloads (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
                + " song INTEGER NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, quality TEXT NOT NULL,"
                + " state INTEGER NOT NULL DEFAULT 0, detail TEXT NOT NULL DEFAULT '', bytes INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX queue ON downloads(owner, state, id)");
        db.execSQL("CREATE UNIQUE INDEX active ON downloads(owner, song, quality) WHERE state = 0");
        createAudioIndex(db);
    }

    // Clearing download history must not detach the files from playback.
    private void createAudioIndex(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE audio_files (owner INTEGER, song INTEGER, uri TEXT, quality TEXT,"
                + " bytes INTEGER, path TEXT, download_id INTEGER, PRIMARY KEY(owner,song,uri))");
        db.execSQL("CREATE INDEX audio_location ON audio_files(uri)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion == 2) {
            db.execSQL("ALTER TABLE audio_files ADD COLUMN path TEXT");
            db.execSQL("ALTER TABLE audio_files ADD COLUMN download_id INTEGER");
            db.execSQL("CREATE INDEX audio_location ON audio_files(uri)");
            return;
        }
        if (oldVersion != 1) return;
        createAudioIndex(db);
        String prefix = new SongDestination("").label() + "/";
        try (Cursor rows = db.rawQuery("SELECT owner,song,detail,quality,bytes,id FROM downloads"
                + " WHERE state=2 AND detail LIKE ? GROUP BY detail HAVING COUNT(*)=1", new String[]{prefix + "%"})) {
            if (!rows.moveToFirst()) return;
            java.util.Map<String, Uri> files;
            try { files = SongDestination.previousDownloads(context); }
            catch (RuntimeException unavailable) { return; }
            do {
                Uri uri = files.get(rows.getString(2).substring(prefix.length()));
                if (uri == null || !readable(new Local(uri, rows.getString(3), rows.getLong(4)))) continue;
                db.execSQL("INSERT OR IGNORE INTO audio_files VALUES(?,?,?,?,?,?,?)",
                        new Object[]{rows.getLong(0), rows.getLong(1), location(uri), rows.getString(3), rows.getLong(4),
                                rows.getString(2), rows.getLong(5)});
            } while (rows.moveToNext());
        }
    }

    record Local(Uri uri, String quality, long bytes) { }

    // Preserve legacy filesystem paths separately from provider URIs.
    private static String location(Uri uri) {
        return "file".equals(uri.getScheme()) ? uri.getPath() : uri.toString();
    }

    private static Uri fileUri(String location) {
        return location.startsWith("content://") ? Uri.parse(location) : Uri.fromFile(new java.io.File(location));
    }

    void completed(long owner, Item item, SongDestination.Saved saved, String quality) {
        if (!AudioQuality.KEYS.contains(quality)) quality = item.quality();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (!pending(owner, item.id())) return;
            db.execSQL("INSERT OR REPLACE INTO audio_files VALUES(?,?,?,?,?,?,?)",
                    new Object[]{owner, item.song(), location(saved.uri()), quality, saved.bytes(),
                            saved.path(), item.id()});
            db.execSQL("UPDATE downloads SET state=2, detail=?, bytes=?, quality=? WHERE owner=? AND id=?",
                    new Object[]{saved.path(), saved.bytes(), quality, owner, item.id()});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        revision.incrementAndGet();
        changedFile(owner, item.song(), true);
    }

    private void changedFile(long owner, long song, boolean cached) {
        var listener = onCacheChange;
        if (listener != null) listener.changed(owner, song, cached);
    }

    private boolean readable(Local file) {
        if (file.bytes() <= 0) return false;
        try {
            if ("file".equals(file.uri().getScheme())) {
                java.io.File path = new java.io.File(file.uri().getPath());
                return path.isFile() && path.canRead() && path.length() == file.bytes();
            }
            if (!"content".equals(file.uri().getScheme())) return false;
            try (var fd = context.getContentResolver().openFileDescriptor(file.uri(), "r")) {
                return fd != null && fd.getStatSize() == file.bytes();
            }
        } catch (IOException | RuntimeException unavailable) { return false; }
    }

    Local best(long owner, long song) {
        Local best = null;
        boolean missing = false;
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT uri,quality,bytes FROM audio_files WHERE owner=? AND song=? ORDER BY rowid DESC",
                new String[]{Long.toString(owner), Long.toString(song)})) {
            while (rows.moveToNext()) {
                Local candidate = new Local(fileUri(rows.getString(0)), rows.getString(1), rows.getLong(2));
                if (best != null && AudioQuality.KEYS.indexOf(best.quality()) <= AudioQuality.KEYS.indexOf(candidate.quality())) continue;
                if (readable(candidate)) best = candidate;
                else missing = true;
                if (best != null && best.quality().equals("original")) break;
            }
        }
        if (missing && best == null) changedFile(owner, song, false);
        return best;
    }

    Set<Long> cachedSongs(long owner) {
        Set<Long> ids = new HashSet<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT song,uri,quality,bytes FROM audio_files WHERE owner=?", new String[]{Long.toString(owner)})) {
            while (rows.moveToNext()) {
                long song = rows.getLong(0);
                if (!ids.contains(song) && readable(new Local(fileUri(rows.getString(1)), rows.getString(2), rows.getLong(3)))) ids.add(song);
            }
        }
        return ids;
    }

    record AudioFile(long song, Local local, String path, long downloadId) { }
    record Usage(List<AudioFile> files, int unavailable) {
        long bytes() { return files.stream().mapToLong(file -> file.local.bytes).sum(); }
    }

    Usage usage(long owner, long song) {
        List<AudioFile> files = new ArrayList<>();
        int unavailable = 0;
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT song,uri,quality,bytes,path,download_id FROM audio_files WHERE owner=?"
                        + (song == 0 ? "" : " AND song=" + song) + " ORDER BY bytes DESC",
                new String[]{Long.toString(owner)})) {
            while (rows.moveToNext()) {
                Local local = new Local(fileUri(rows.getString(1)), rows.getString(2), rows.getLong(3));
                if (!readable(local)) { unavailable++; continue; }
                String path = rows.getString(4);
                if (path == null) path = SongDestination.displayName(context, local.uri);
                files.add(new AudioFile(rows.getLong(0), local, path, rows.getLong(5)));
            }
        }
        return new Usage(files, unavailable);
    }

    // Only delete the exact indexed file confirmed by the user. Never traverse the selected directory.
    synchronized boolean deleteFile(long owner, AudioFile file) {
        Local local = file.local;
        String uri = location(local.uri);
        SQLiteDatabase db = getWritableDatabase();
        try (Cursor rows = db.rawQuery("SELECT owner,song,bytes,quality,download_id FROM audio_files WHERE uri=?",
                new String[]{uri})) {
            if (rows.getCount() != 1 || !rows.moveToFirst() || rows.getLong(0) != owner
                    || rows.getLong(1) != file.song || rows.getLong(2) != local.bytes
                    || !rows.getString(3).equals(local.quality) || rows.getLong(4) != file.downloadId) return false;
        }
        try {
            String name = SongDestination.displayName(context, local.uri);
            if (name.isEmpty() || !(file.path.equals(name) || file.path.endsWith("/" + name))
                    || !readable(local) || !SongDestination.deleteAudio(context, local.uri)) return false;
        } catch (IOException | RuntimeException unavailable) { return false; }
        db.beginTransaction();
        try {
            db.delete("audio_files", "owner=? AND song=? AND uri=? AND COALESCE(download_id,0)=?",
                    new String[]{Long.toString(owner), Long.toString(file.song), uri, Long.toString(file.downloadId)});
            if (file.downloadId > 0) db.delete("downloads", "owner=? AND id=? AND state=2",
                    new String[]{Long.toString(owner), Long.toString(file.downloadId)});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        revision.incrementAndGet();
        changedFile(owner, file.song, best(owner, file.song) != null);
        return true;
    }

    long revision() { return revision.get(); }

    int enqueue(long owner, List<MusicCatalog.Song> songs, String quality) {
        SQLiteDatabase db = getWritableDatabase();
        int added = 0;
        db.beginTransaction();
        try (var insert = db.compileStatement("INSERT OR IGNORE INTO downloads(owner,song,title,artist,quality) VALUES(?,?,?,?,?)")) {
            insert.bindLong(1, owner);
            insert.bindString(5, quality);
            for (MusicCatalog.Song song : songs) {
                if ("original".equals(quality)) {
                    Local local = best(owner, song.id());
                    if (local != null && quality.equals(local.quality())) continue;
                }
                insert.bindLong(2, song.id());
                insert.bindString(3, song.title());
                insert.bindString(4, song.artists());
                if (insert.executeInsert() != -1) added++;
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (added > 0) revision.incrementAndGet();
        return added;
    }

    private Cursor query(long owner, String suffix) {
        return getReadableDatabase().rawQuery("SELECT id,song,title,artist,quality,state,detail,bytes"
                + " FROM downloads WHERE owner=? " + suffix, new String[]{Long.toString(owner)});
    }

    private static Item read(Cursor row) {
        return new Item(row.getLong(0), row.getLong(1), row.getString(2), row.getString(3),
                row.getString(4), row.getInt(5), row.getString(6), row.getLong(7));
    }

    Item next(long owner) {
        try (Cursor rows = query(owner, "AND state=0 ORDER BY id LIMIT 1")) {
            return rows.moveToFirst() ? read(rows) : null;
        }
    }

    List<Item> items(long owner) {
        List<Item> result = new ArrayList<>();
        try (Cursor rows = query(owner, "ORDER BY state, CASE WHEN state=0 THEN id ELSE -id END")) {
            while (rows.moveToNext()) result.add(read(rows));
        }
        return result;
    }

    boolean removed(long owner, long id) {
        try (Cursor rows = query(owner, "AND id=" + id)) { return !rows.moveToFirst(); }
    }

    boolean pending(long owner, long id) {
        try (Cursor rows = query(owner, "AND state=0 AND id=" + id)) {
            return rows.moveToFirst();
        }
    }

    void finish(long owner, long id, int state, String detail, long bytes) {
        ContentValues values = new ContentValues();
        values.put("state", state);
        values.put("detail", detail);
        values.put("bytes", bytes);
        if (getWritableDatabase().update("downloads", values, "owner=? AND id=? AND state=0",
                new String[]{Long.toString(owner), Long.toString(id)}) > 0) revision.incrementAndGet();
    }

    int retry(long owner, long id) {
        ContentValues values = new ContentValues();
        values.put("state", QUEUED);
        values.put("detail", "");
        return changed(getWritableDatabase().updateWithOnConflict("downloads", values,
                "owner=? AND state=1" + (id == 0 ? "" : " AND id=" + id),
                new String[]{Long.toString(owner)}, SQLiteDatabase.CONFLICT_IGNORE));
    }

    int remove(long owner, long id) {
        int count = changed(getWritableDatabase().delete("downloads", "owner=? AND id=? AND state<>2",
                new String[]{Long.toString(owner), Long.toString(id)}));
        if (count > 0) {
            new SongPartial(context, owner, id).clear();
            SongDownloadService.queueChanged(owner);
        }
        return count;
    }

    int clearCompleted(long owner) {
        return changed(getWritableDatabase().delete("downloads", "owner=? AND state=2",
                new String[]{Long.toString(owner)}));
    }

    private int changed(int count) {
        if (count > 0) revision.incrementAndGet();
        return count;
    }
}
