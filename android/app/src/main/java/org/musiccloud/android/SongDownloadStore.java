package org.musiccloud.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** The queue survives process death. An interrupted transfer stays queued until resumed. */
final class SongDownloadStore extends SQLiteOpenHelper {
    static final int QUEUED = 0, FAILED = 1, DONE = 2;
    record Item(long id, long song, String title, String artist, String quality, int state, String detail, long bytes) { }
    private static SongDownloadStore instance;
    private final AtomicLong revision = new AtomicLong();

    static synchronized SongDownloadStore get(Context context) {
        if (instance == null) instance = new SongDownloadStore(context.getApplicationContext());
        return instance;
    }

    SongDownloadStore(Context context) { super(context, "song-downloads.db", null, 1); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE downloads (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
                + " song INTEGER NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL, quality TEXT NOT NULL,"
                + " state INTEGER NOT NULL DEFAULT 0, detail TEXT NOT NULL DEFAULT '', bytes INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX queue ON downloads(owner, state, id)");
        db.execSQL("CREATE UNIQUE INDEX active ON downloads(owner, song, quality) WHERE state = 0");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unknown download database version");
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
        return changed(getWritableDatabase().delete("downloads", "owner=? AND id=? AND state<>2",
                new String[]{Long.toString(owner), Long.toString(id)}));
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
