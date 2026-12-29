package org.musiccloud.android;

import java.util.ArrayList;
import java.util.Comparator;

import org.json.JSONObject;

/** The local clock is SystemClock.elapsedRealtime(), including device sleep. */
final class TogetherClock {
    private record Sample(long delay, long offset) {}
    private final ArrayList<Sample> samples = new ArrayList<>();
    long offset, rtt;
    long lastDelay = -1L;

    void seed(long server, long local) {
        samples.clear();
        offset = server - local;
        lastDelay = -1L;
    }

    void sample(long sent, long server, long received) {
        long delay = received - sent;
        if (delay < 0 || delay > 3000) return;
        lastDelay = delay;
        long previousOffset = offset;
        int priorCount = samples.size();
        samples.add(new Sample(delay, server - sent - delay / 2));
        if (samples.size() > 9) samples.remove(0);
        ArrayList<Sample> ordered = new ArrayList<>(samples);
        ordered.sort(Comparator.comparingLong(Sample::delay));
        rtt = ordered.get(0).delay;
        ordered.removeIf(s -> s.delay > 2 * rtt + 40);
        var best = ordered.subList(0, Math.min(ordered.size(), 3));
        best.sort(Comparator.comparingLong(Sample::offset));
        long candidate = best.get(best.size() / 2).offset;
        // Dampen single-sample jitter jumps during steady playback while trusting low-RTT samples.
        if (priorCount >= 3 && delay > rtt * 1.5 + 25 && Math.abs(candidate - previousOffset) > 120) {
            offset = previousOffset + (long) Math.signum(candidate - previousOffset) * 120L;
        } else {
            offset = candidate;
        }
    }

    long startDelay(JSONObject state, long local) {
        return state.isNull("start_at_ms") ? 0 : Math.max(0, state.optLong("start_at_ms") - (local + offset));
    }

    long target(JSONObject state, long local) {
        long elapsed = state.optBoolean("playing") || !state.isNull("start_at_ms")
                ? Math.max(0, local + offset - state.optLong("updated_at_ms")) : 0;
        JSONObject song = state.optJSONObject("current");
        return song == null ? 0 : Math.min(song.optLong("duration_ms"),
                state.optLong("position_ms") + Math.round(elapsed * state.optDouble("playback_rate", 1)));
    }

    static float factor(long delta, boolean dynamic) {
        if (!dynamic || Math.abs(delta) < 100) return 1f;
        return 1f + Math.signum(delta) * (Math.abs(delta) < 300 ? .02f : Math.abs(delta) < 800 ? .045f : .06f);
    }

    record SyncDecision(float factor, boolean seek, long targetPosMs) { }

    /**
     * Hysteretic, buffer-aware sync calibrator (P0-02).
     * Prevents buffer -> seek -> rebuffer death loops while keeping manual seeks instantaneous.
     */
    static final class SyncCalibrator {
        static final long ENTER_ADJUST_MS = 100L;
        static final long EXIT_ADJUST_MS = 65L;
        static final long SEEK_COOLDOWN_NORMAL_MS = 2_200L;
        static final long SEEK_COOLDOWN_WEAK_MS = 3_500L;
        static final long SEEK_DEDUP_WINDOW_MS = 2_500L;
        static final long SEEK_DEDUP_RADIUS_MS = 250L;

        private boolean adjustingSpeed;
        private long lastSeekAtMs = -1L;
        private long lastSeekTargetMs = -1L;
        private long recoverUntilMs = -1L;
        private long lastAbsDelta = Long.MAX_VALUE;
        private long lastMeasuredErrorMs = Long.MIN_VALUE;
        private int autoSeekCount;

        void reset() {
            adjustingSpeed = false;
            lastSeekAtMs = -1L;
            lastSeekTargetMs = -1L;
            recoverUntilMs = -1L;
            lastAbsDelta = Long.MAX_VALUE;
            lastMeasuredErrorMs = Long.MIN_VALUE;
        }

        void onBufferingEnded(long nowMs, int recentRebuffers30s) {
            long guard = 750L + Math.min(3, Math.max(0, recentRebuffers30s)) * 250L;
            recoverUntilMs = Math.max(recoverUntilMs, nowMs + guard);
            adjustingSpeed = false;
        }

        boolean isRecovering(long nowMs) {
            return recoverUntilMs > 0 && nowMs < recoverUntilMs;
        }

        boolean hasMeasuredError() { return lastMeasuredErrorMs != Long.MIN_VALUE; }

        /** actual - target in milliseconds. */
        long lastMeasuredErrorMs() { return lastMeasuredErrorMs; }

        int autoSeekCount() { return autoSeekCount; }

        private boolean canAutoSeek(long nowMs, long targetPosMs, long cooldownMs) {
            if (lastSeekAtMs >= 0 && nowMs - lastSeekAtMs < cooldownMs) return false;
            if (lastSeekAtMs >= 0 && nowMs - lastSeekAtMs < SEEK_DEDUP_WINDOW_MS
                    && Math.abs(targetPosMs - lastSeekTargetMs) < SEEK_DEDUP_RADIUS_MS) {
                return false;
            }
            return true;
        }

        SyncDecision evaluate(long nowMs, long targetPosMs, long actualPosMs, long bufferedAheadMs,
                              boolean playing, boolean buffering, boolean dynamic,
                              boolean explicitForce, int recentRebuffers30s) {
            long delta = targetPosMs - actualPosMs;
            long abs = Math.abs(delta);
            lastMeasuredErrorMs = actualPosMs - targetPosMs;

            if (buffering) {
                adjustingSpeed = false;
                return new SyncDecision(1f, false, targetPosMs);
            }

            // Explicit authoritative events (user seek, track load, resume) bypass auto cooldown.
            if (explicitForce) {
                adjustingSpeed = false;
                lastAbsDelta = abs;
                if (abs > 45L) {
                    lastSeekAtMs = nowMs;
                    lastSeekTargetMs = targetPosMs;
                    return new SyncDecision(1f, true, targetPosMs);
                }
                return new SyncDecision(1f, false, targetPosMs);
            }

            long cooldown = recentRebuffers30s >= 2 ? SEEK_COOLDOWN_WEAK_MS : SEEK_COOLDOWN_NORMAL_MS;
            if (!playing) {
                adjustingSpeed = false;
                lastAbsDelta = abs;
                if (abs > 100L && canAutoSeek(nowMs, targetPosMs, 1_800L)) {
                    lastSeekAtMs = nowMs;
                    lastSeekTargetMs = targetPosMs;
                    autoSeekCount++;
                    return new SyncDecision(1f, true, targetPosMs);
                }
                return new SyncDecision(1f, false, targetPosMs);
            }

            // Post-buffering observation window: protect playback continuity before any hard seek.
            if (isRecovering(nowMs)) {
                lastAbsDelta = abs;
                if (abs > 3_500L && bufferedAheadMs >= 2_500L && canAutoSeek(nowMs, targetPosMs, cooldown)) {
                    adjustingSpeed = false;
                    lastSeekAtMs = nowMs;
                    lastSeekTargetMs = targetPosMs;
                    autoSeekCount++;
                    return new SyncDecision(1f, true, targetPosMs);
                }
                if (dynamic && abs >= 150L) {
                    adjustingSpeed = true;
                    return new SyncDecision(1f + Math.signum(delta) * (abs < 400L ? .02f : .045f), false, targetPosMs);
                }
                adjustingSpeed = false;
                return new SyncDecision(1f, false, targetPosMs);
            }

            if (!dynamic) {
                adjustingSpeed = false;
                lastAbsDelta = abs;
                if (abs >= 350L && canAutoSeek(nowMs, targetPosMs, cooldown)) {
                    lastSeekAtMs = nowMs;
                    lastSeekTargetMs = targetPosMs;
                    autoSeekCount++;
                    return new SyncDecision(1f, true, targetPosMs);
                }
                return new SyncDecision(1f, false, targetPosMs);
            }

            long deadband = adjustingSpeed ? EXIT_ADJUST_MS : ENTER_ADJUST_MS;
            if (abs < deadband) {
                adjustingSpeed = false;
                lastAbsDelta = abs;
                return new SyncDecision(1f, false, targetPosMs);
            }

            adjustingSpeed = true;
            if (abs < 300L) {
                lastAbsDelta = abs;
                return new SyncDecision(1f + Math.signum(delta) * .02f, false, targetPosMs);
            }
            if (abs < 800L) {
                lastAbsDelta = abs;
                return new SyncDecision(1f + Math.signum(delta) * .045f, false, targetPosMs);
            }
            if (abs <= 1_500L) {
                boolean shrinking = abs + 20L < lastAbsDelta;
                lastAbsDelta = abs;
                // Avoid seeking into an unbuffered region when behind.
                if (delta > 0 && bufferedAheadMs < delta + 1_500L) {
                    return new SyncDecision(1.06f, false, targetPosMs);
                }
                if (!shrinking && bufferedAheadMs >= Math.max(0L, delta) + 2_000L
                        && canAutoSeek(nowMs, targetPosMs, cooldown)) {
                    adjustingSpeed = false;
                    lastSeekAtMs = nowMs;
                    lastSeekTargetMs = targetPosMs;
                    autoSeekCount++;
                    return new SyncDecision(1f, true, targetPosMs);
                }
                return new SyncDecision(1f + Math.signum(delta) * .06f, false, targetPosMs);
            }

            // > 1500ms: single guarded seek once buffer allows (or extreme drift > 4000ms).
            lastAbsDelta = abs;
            if (delta > 0 && recentRebuffers30s >= 2 && bufferedAheadMs < 1_500L && abs <= 4_000L) {
                return new SyncDecision(1.06f, false, targetPosMs);
            }
            if (canAutoSeek(nowMs, targetPosMs, cooldown)) {
                adjustingSpeed = false;
                lastSeekAtMs = nowMs;
                lastSeekTargetMs = targetPosMs;
                autoSeekCount++;
                return new SyncDecision(1f, true, targetPosMs);
            }
            return new SyncDecision(1f + Math.signum(delta) * .06f, false, targetPosMs);
        }
    }
}
