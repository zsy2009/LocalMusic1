package org.musiccloud.android;

import android.content.SharedPreferences;
import android.os.Bundle;

import androidx.media3.common.MediaItem;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

record PlaybackSource(Kind kind, long playlistId, String name, String query) {
    enum Kind { SONGS, FAVORITES, PLAYLIST, FOLDER, ARTIST, ALBUM }

    private static final String SOURCE = "playbackSource";
    private static final String OWNER = "playbackOwner";
    static final PlaybackSource ALL = new PlaybackSource(Kind.SONGS, 0, "", "");

    static PlaybackSource home(MusicCatalog.Song song) {
        return song.folder().isEmpty() ? ALL : new PlaybackSource(Kind.FOLDER, 0, song.folder(), "");
    }

    boolean sameView(PlaybackSource other) {
        return kind == other.kind && playlistId == other.playlistId && query.equals(other.query)
                && (kind == Kind.PLAYLIST || name.equals(other.name));
    }

    boolean includes(MusicCatalog.Song song) {
        return switch (kind) {
            case FOLDER -> name.equals(song.folder());
            case ALBUM -> name.equals(song.album());
            case ARTIST -> song.artistNames().contains(name);
            default -> true;
        };
    }

    PlaybackSource withoutSearch() {
        return query.isEmpty() ? this : new PlaybackSource(kind, playlistId, name, "");
    }

    PlaybackSource forSong(MusicCatalog.Song song) {
        if (!includes(song)) return home(song);
        return song.matches(query.trim().toLowerCase(Locale.ROOT)) ? this : withoutSearch();
    }

    Bundle metadata(long user) {
        Bundle data = new Bundle();
        data.putLong(OWNER, user);
        data.putString(SOURCE, MusicCloudApi.json("kind", kind.name(), "playlist", playlistId,
                "name", name, "query", query).toString());
        return data;
    }

    // The service receives lock-screen and automatic track changes even without an Activity.
    static void remember(SharedPreferences prefs, MediaItem item) {
        Bundle data = item.mediaMetadata.extras;
        if (data == null || data.getLong(OWNER) <= 0 || !data.containsKey(SOURCE)) return;
        long user = data.getLong(OWNER);
        prefs.edit().putLong("playing_song_" + user, Long.parseLong(item.mediaId))
                .putString("playing_source_" + user, data.getString(SOURCE)).apply();
    }

    static long lastSong(SharedPreferences prefs, long user, long fallback) {
        return prefs.getLong("playing_song_" + user, fallback);
    }

    static PlaybackSource read(SharedPreferences prefs, long user, MusicCatalog.Song song, MediaItem live) {
        Bundle data = live == null ? null : live.mediaMetadata.extras;
        String encoded = data != null && data.getLong(OWNER) == user ? data.getString(SOURCE) : null;
        if (encoded == null && lastSong(prefs, user, 0) == song.id()) {
            encoded = prefs.getString("playing_source_" + user, null);
        }
        if (encoded != null) try {
            JSONObject source = new JSONObject(encoded);
            Kind kind = Kind.valueOf(source.getString("kind"));
            long playlist = source.optLong("playlist");
            if (kind != Kind.PLAYLIST || playlist > 0) {
                return new PlaybackSource(kind, playlist, source.optString("name"), source.optString("query")).forSong(song);
            }
        } catch (JSONException | IllegalArgumentException ignored) {
            // Older or incomplete state can still be restored by song ID.
        }
        return home(song);
    }
}
