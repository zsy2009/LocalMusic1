package org.musiccloud.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class AudioQuality {
    static final List<String> KEYS = Collections.unmodifiableList(Arrays.asList(
            "original", "hires", "lossless", "high", "standard"));
    static final AudioQuality UNKNOWN = new AudioQuality(null);

    private final String source;
    final List<String> available;

    AudioQuality(JSONObject info) {
        source = info == null ? "" : sourceFormat(info);
        JSONArray options = info == null ? null : info.optJSONArray("available_qualities");
        List<String> keys = new ArrayList<>();
        keys.add("original");
        if (options != null) for (String key : KEYS) {
            if (key.equals("original")) continue;
            for (int i = 0; i < options.length(); i++) {
                if (key.equals(options.optString(i))) {
                    keys.add(key);
                    break;
                }
            }
        }
        available = Collections.unmodifiableList(keys);
    }

    private static String sourceFormat(JSONObject info) {
        int rate = info.optInt("sample_rate");
        int depth = info.optInt("bits_per_sample");
        long bitrate = info.optLong("bit_rate");
        List<String> parts = new ArrayList<>();
        if (rate > 0) parts.add(BigDecimal.valueOf(rate, 3).stripTrailingZeros().toPlainString() + "kHz");
        if (depth > 0 && info.optBoolean("is_lossless", true)) parts.add(depth + "bit");
        else if (bitrate > 0) parts.add(Math.round(bitrate / 1000.0) + "kbps");
        return String.join("/", parts);
    }

    // Transcoding targets in backend/audio_quality.py. Original always uses the file itself.
    String label(String key) {
        return switch (key) {
            case "hires" -> "Hi-Res · 96kHz/24bit";
            case "lossless" -> "无损 · 44.1kHz/16bit";
            case "high" -> "高品质 · MP3 320kbps";
            case "standard" -> "标准 · AAC 120kbps";
            default -> "原声 · " + (source.isEmpty() ? "随曲目取最高音质" : source);
        };
    }

    CharSequence[] labels(List<String> keys) {
        return keys.stream().map(this::label).toArray(CharSequence[]::new);
    }
}
