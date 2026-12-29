package org.musiccloud.android;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Windowed network health & hysteresis evaluator (P1-07).
 * Reuses existing 15s heartbeat RTT samples + rebuffer history without adding extra pings.
 */
final class TogetherNetworkHealth {
    enum Level {
        CONNECTED,
        FLUCTUATING,
        RECONNECTING,
        DISCONNECTED,
        AWAY,
        PREPARING
    }

    record Summary(Level level, String label, long rttMs, long oneWayEstimateMs) { }

    private static final int WINDOW = 6;
    private final ArrayDeque<Long> rttWindow = new ArrayDeque<>();
    private boolean fluctuating;
    private int stableRttStreak;
    private long lastRttMs = -1L;

    void reset() {
        rttWindow.clear();
        fluctuating = false;
        stableRttStreak = 0;
        lastRttMs = -1L;
    }

    void recordRttSample(long rttMs) {
        if (rttMs < 0 || rttMs > 10_000L) return;
        lastRttMs = rttMs;
        rttWindow.addLast(rttMs);
        if (rttWindow.size() > WINDOW) rttWindow.removeFirst();

        if (rttMs < 240L) stableRttStreak++;
        else stableRttStreak = 0;

        long[] recent = recentTail(3);
        if (recent.length >= 2) {
            long[] sorted = Arrays.copyOf(recent, recent.length);
            Arrays.sort(sorted);
            long median = sorted[sorted.length / 2];
            long spread = sorted[sorted.length - 1] - sorted[0];
            if (!fluctuating) {
                if (median >= 380L || spread >= 260L) fluctuating = true;
            } else if (stableRttStreak >= 2 && median < 240L) {
                fluctuating = false;
            }
        }
    }

    long lastRttMs() { return lastRttMs; }

    long oneWayEstimateMs() { return lastRttMs >= 0 ? Math.round(lastRttMs / 2.0) : -1L; }

    Summary evaluate(boolean ready, boolean pendingReconnect, boolean silentReconnect, boolean away,
                     boolean preparing, int readyCount, int participantCount, int recentRebuffers30s) {
        if (away) {
            return new Summary(Level.AWAY, "暂时离开", lastRttMs, oneWayEstimateMs());
        }
        if (!ready) {
            if (pendingReconnect) {
                return silentReconnect
                        ? new Summary(Level.CONNECTED, "已连接", lastRttMs, oneWayEstimateMs())
                        : new Summary(Level.RECONNECTING, "正在重连", lastRttMs, oneWayEstimateMs());
            }
            return new Summary(Level.DISCONNECTED, "连接中断", lastRttMs, oneWayEstimateMs());
        }
        if (preparing && participantCount > 0) {
            return new Summary(Level.PREPARING, "已就绪 " + readyCount + "/" + participantCount,
                    lastRttMs, oneWayEstimateMs());
        }
        boolean degraded = fluctuating || recentRebuffers30s >= 2;
        if (degraded) {
            return new Summary(Level.FLUCTUATING, "网络波动", lastRttMs, oneWayEstimateMs());
        }
        return new Summary(Level.CONNECTED, "已连接", lastRttMs, oneWayEstimateMs());
    }

    private long[] recentTail(int max) {
        int n = Math.min(max, rttWindow.size());
        long[] out = new long[n];
        int skip = rttWindow.size() - n;
        int i = 0;
        for (long v : rttWindow) {
            if (skip-- > 0) continue;
            out[i++] = v;
        }
        return out;
    }
}
