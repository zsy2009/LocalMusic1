package org.musiccloud.android;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Properties;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Okio;

/** Private staging file. Only expose a complete response to MediaStore or a document provider. */
final class SongPartial {
    private static final Pattern RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private final File data;
    private final File header;
    private final Properties meta = new Properties();
    private long total;

    SongPartial(Context context, long owner, long id) {
        File dir = new File(context.getCacheDir(), "song-parts");
        data = new File(dir, owner + "-" + id + ".part");
        header = new File(dir, data.getName() + ".meta");
    }

    void clear() {
        data.delete();
        header.delete();
        meta.clear();
        total = 0;
    }

    interface Fetch {
        Response open(long offset, String etag) throws IOException;
    }

    private boolean load() {
        if (!data.isFile() || !header.isFile()) return false;
        try (var input = Files.newInputStream(header.toPath())) {
            meta.load(input);
            total = Long.parseLong(meta.getProperty("total"));
            return total > 0 && data.length() > 0 && data.length() <= total
                    && meta.getProperty("mime", "").startsWith("audio/")
                    && (data.length() == total || strong(meta.getProperty("etag", "")));
        } catch (IOException | RuntimeException ignored) { return false; }
    }

    long remaining(long estimate) {
        return load() ? total - data.length() : estimate;
    }

    private static boolean strong(String etag) {
        return etag.length() > 2 && etag.startsWith("\"") && etag.endsWith("\"");
    }

    private boolean matches(Response response, long offset) {
        var range = RANGE.matcher(response.header("Content-Range", ""));
        return range.matches() && range.group(1).equals(Long.toString(offset))
                && range.group(2).equals(Long.toString(total - 1))
                && range.group(3).equals(Long.toString(total))
                && meta.getProperty("etag").equals(response.header("ETag"))
                && (response.body().contentLength() < 0 || response.body().contentLength() == total - offset);
    }

    void receive(Fetch fetch, String requested, SongDestination.Progress progress) throws IOException {
        if (!load()) clear();
        if (total > 0 && total == data.length()) return;
        Files.createDirectories(data.getParentFile().toPath());
        while (true) {
            long offset = data.length();
            progress.update(offset, total);
            try (Response response = fetch.open(offset, meta.getProperty("etag", ""))) {
                var body = response.body();
                if (body == null) throw new IOException("未收到歌曲。");
                if (response.code() == 206 && offset > 0 && !matches(response, offset)) {
                    clear();
                    if (data.exists()) throw new IOException("无法清除过期的下载片段。");
                    continue;
                }
                var mime = body.contentType();
                if (mime == null || !"audio".equals(mime.type())) throw new IOException("服务器未返回音频。");
                if (response.code() == 200) {
                    // If-Range was rejected or ignored. This body starts at byte zero.
                    clear();
                    offset = 0;
                    total = body.contentLength();
                    meta.setProperty("total", Long.toString(total));
                    meta.setProperty("mime", mime.toString());
                    meta.setProperty("quality", response.header("X-MusicCloud-Quality", requested));
                    meta.setProperty("etag", response.header("ETag", ""));
                } else if (response.code() != 206 || offset == 0) {
                    throw new IOException("下载范围无效。");
                }
                try (var output = new FileOutputStream(data, offset > 0); var input = body.byteStream()) {
                    if (offset == 0) saveMeta();
                    byte[] buffer = new byte[64 * 1024];
                    long written = offset;
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (total >= 0 && written + count > total) {
                            clear();
                            throw new IOException("歌曲长度不符。");
                        }
                        output.write(buffer, 0, count);
                        written += count;
                        progress.update(written, total);
                    }
                    if (written == 0 || (total >= 0 && written != total)) throw new IOException("歌曲下载不完整。");
                    if (total < 0) {
                        total = written;
                        meta.setProperty("total", Long.toString(total));
                        saveMeta();
                    }
                }
                return;
            } catch (MusicCloudApi.HttpError error) {
                if (offset == 0 || error.status != 416) throw error;
                clear();
                if (data.exists()) throw error;
            }
        }
    }

    private void saveMeta() throws IOException {
        try (var output = new FileOutputStream(header)) { meta.store(output, null); }
    }

    String quality() { return meta.getProperty("quality"); }

    ResponseBody body() throws IOException {
        if (total <= 0 || data.length() != total) throw new IOException("歌曲下载不完整。");
        return ResponseBody.create(Okio.buffer(Okio.source(data)), MediaType.get(meta.getProperty("mime")), total);
    }
}
