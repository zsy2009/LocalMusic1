package org.musiccloud.android;

import java.util.ArrayList;
import java.util.Comparator;

import org.json.JSONObject;

/** The local clock is SystemClock.elapsedRealtime(), including device sleep. */
final class TogetherClock {
    private record Sample(long delay, long offset) {}
    private final ArrayList<Sample> samples = new ArrayList<>();
    long offset, rtt;

    void seed(long server, long local) {
        samples.clear();
        offset = server - local;
    }

    void sample(long sent, long server, long received) {
        long delay = received - sent;
        if (delay < 0 || delay > 3000) return;
        samples.add(new Sample(delay, server - sent - delay / 2));
        if (samples.size() > 9) samples.remove(0);
        ArrayList<Sample> ordered = new ArrayList<>(samples);
        ordered.sort(Comparator.comparingLong(Sample::delay));
        rtt = ordered.get(0).delay;
        ordered.removeIf(s -> s.delay > 2 * rtt + 40);
        var best = ordered.subList(0, Math.min(ordered.size(), 3));
        best.sort(Comparator.comparingLong(Sample::offset));
        offset = best.get(best.size() / 2).offset;
    }

    long target(JSONObject state, long local) {
        long elapsed = state.optBoolean("playing") ? Math.max(0, local + offset - state.optLong("updated_at_ms")) : 0;
        JSONObject song = state.optJSONObject("current");
        return song == null ? 0 : Math.min(song.optLong("duration_ms"),
                state.optLong("position_ms") + Math.round(elapsed * state.optDouble("playback_rate", 1)));
    }

    static float factor(long delta, boolean dynamic) {
        if (!dynamic || Math.abs(delta) < 100) return 1f;
        return 1f + Math.signum(delta) * (Math.abs(delta) < 300 ? .025f : .06f);
    }
}
