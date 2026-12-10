package org.musiccloud.android;

import android.os.Bundle;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static org.musiccloud.android.MusicCloudApi.text;

final class MusicCatalog {
    record Song(long id, String title, String artists, String album, String folder, String cover,
                long durationMs, boolean customCover, boolean customLyrics) {
        MediaItem mediaItem(String quality) {
            Bundle extras = new Bundle();
            extras.putString(PlaybackService.QUALITY, quality);
            return new MediaItem.Builder().setMediaId(Long.toString(id)).setMediaMetadata(new MediaMetadata.Builder()
                    .setTitle(title).setArtist(artists).setAlbumTitle(album).setIsPlayable(true)
                    .setArtworkUri(PlaybackTransport.artworkUri(cover)).setExtras(extras).build()).build();
        }

        boolean matches(String query) {
            return query.isEmpty() || title.toLowerCase(Locale.ROOT).contains(query) || artists.toLowerCase(Locale.ROOT).contains(query)
                    || album.toLowerCase(Locale.ROOT).contains(query);
        }

        String subtitle() { return album.isEmpty() ? artists : artists + " · " + album; }

        Song withAssets(String path, boolean hasCover, boolean hasLyrics) {
            return new Song(id, title, artists, album, folder, path, durationMs, hasCover, hasLyrics);
        }
    }

    record Playlist(long id, String name) { }

    static List<Song> songs(JSONArray items) {
        List<Song> songs = new ArrayList<>(items.length());
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optLong("SongID") < 1) continue;
            List<String> artists = new ArrayList<>();
            JSONArray names = item.optJSONArray("Artists");
            if (names != null) {
                for (int j = 0; j < names.length(); j++) {
                    if (!names.isNull(j) && !names.optString(j).isEmpty()) artists.add(names.optString(j));
                }
            }
            String title = text(item, "Title");
            songs.add(new Song(item.optLong("SongID"), title.isEmpty() ? "未知歌曲" : title,
                    artists.isEmpty() ? "未知歌手" : String.join("、", artists), text(item, "Album"),
                    text(item, "Folder"), text(item, "CoverPath"), Math.max(0, Math.round(item.optDouble("Duration", 0) * 1000)),
                    item.optBoolean("HasCustomCover"), item.optBoolean("HasCustomLyrics")));
        }
        return Collections.unmodifiableList(songs);
    }

    static List<Playlist> playlists(JSONArray items) {
        List<Playlist> lists = new ArrayList<>(items.length());
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && item.optLong("PlaylistID") > 0) {
                lists.add(new Playlist(item.optLong("PlaylistID"), text(item, "Name")));
            }
        }
        return Collections.unmodifiableList(lists);
    }

    static String clock(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        long hours = seconds / 3600;
        return hours == 0 ? String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60);
    }

    private MusicCatalog() { }
}
