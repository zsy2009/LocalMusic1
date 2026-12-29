package org.musiccloud.android;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Weak-network adaptive audio quality controller (P1-02).
 * Strictly separates the user's long-term preferred quality from the temporary
 * per-track effective quality, guarantees every auto-downgrade reduces estimated bandwidth
 * demand using real per-song available qualities, and exposes a pure side-effect-free peek
 * for next-track preloading.
 */
final class AdaptiveQualityController {
    static final String POLICY_ADAPTIVE = "adaptive";
    static final String POLICY_SMOOTH = "smooth";
    static final String POLICY_LOCKED = "locked";

    static final long REBUFFER_WINDOW_MS = 30_000L;
    static final long DOWNGRADE_COOLDOWN_MS = 15_000L;
    static final long RECOVERY_COOLDOWN_MS = 45_000L;
    static final long INITIAL_STALL_THRESHOLD_MS = 4_500L;

    static final List<String> LADDER = Collections.unmodifiableList(
            Arrays.asList("original", "hires", "lossless", "high", "standard"));

    /** Safe conservative fallback before /api/song_info/{id} finishes loading (never assumes hires/lossless). */
    static final List<String> CONSERVATIVE_FALLBACK = Collections.unmodifiableList(
            Arrays.asList("original", "high", "standard"));

    private record RebufferEvent(long endAtMs, long durationMs) { }
    private record Selection(String quality, boolean autoAdjusted) { }

    private final ArrayDeque<RebufferEvent> rebuffers = new ArrayDeque<>();
    private long activeRebufferStartMs = -1L;
    private long rollingThroughputBps;
    private int lowThroughputStreak;
    private long lastDowngradeAtMs = -1L;
    private String manualLockedSongId = "";
    private String activeQuality = "original";
    private boolean autoAdjusted;

    void recordTransferSample(long bytes, long elapsedMs) {
        if (bytes <= 0 || elapsedMs <= 0) return;
        long bps = Math.max(1L, bytes * 8_000L / elapsedMs);
        rollingThroughputBps = rollingThroughputBps <= 0
                ? bps
                : Math.round(rollingThroughputBps * 0.65 + bps * 0.35);
    }

    long rollingThroughputBps() { return rollingThroughputBps; }

    void onRebufferStart(long nowMs) {
        if (activeRebufferStartMs < 0) activeRebufferStartMs = nowMs;
    }

    void onRebufferEnd(long nowMs) {
        if (activeRebufferStartMs < 0) return;
        long duration = Math.max(0L, nowMs - activeRebufferStartMs);
        activeRebufferStartMs = -1L;
        if (duration >= 250L) {
            rebuffers.addLast(new RebufferEvent(nowMs, duration));
        }
        pruneRebuffers(nowMs);
    }

    int recentRebufferCount(long nowMs) {
        pruneRebuffers(nowMs);
        return rebuffers.size() + (activeRebufferStartMs >= 0 && nowMs - activeRebufferStartMs >= 250L ? 1 : 0);
    }

    long recentRebufferDurationMs(long nowMs) {
        pruneRebuffers(nowMs);
        long total = 0L;
        for (RebufferEvent e : rebuffers) total += e.durationMs;
        if (activeRebufferStartMs >= 0) total += Math.max(0L, nowMs - activeRebufferStartMs);
        return total;
    }

    void markManualSelection(String songId, String quality) {
        manualLockedSongId = songId == null ? "" : songId;
        activeQuality = normalize(quality);
        autoAdjusted = false;
        lowThroughputStreak = 0;
    }

    String manualLockedSongId() { return manualLockedSongId; }

    boolean isAutoAdjusted() { return autoAdjusted; }

    String activeQuality() { return activeQuality; }

    void resetForSession() {
        rebuffers.clear();
        activeRebufferStartMs = -1L;
        lowThroughputStreak = 0;
        lastDowngradeAtMs = -1L;
        manualLockedSongId = "";
        autoAdjusted = false;
    }

    void onServerFallbackToOriginal() {
        activeQuality = "original";
        autoAdjusted = false;
    }

    /**
     * Re-evaluates the effective quality for an already-loaded track when the user changes
     * the adaptive quality policy or global preferred quality.
     */
    String applyPolicyOrPreferredChange(String songId, String preferred, List<String> available,
                                        long sourceBitrateBps, String policy, boolean metered,
                                        boolean inTogether, long nowMs, boolean resetDowngradeHistory) {
        manualLockedSongId = "";
        lowThroughputStreak = 0;
        if (resetDowngradeHistory || POLICY_LOCKED.equals(policy)) {
            lastDowngradeAtMs = -1L;
            autoAdjusted = false;
        }
        Selection chosen = computeNextSelection(preferred, available, sourceBitrateBps,
                policy, metered, inTogether, nowMs);
        activeQuality = chosen.quality();
        autoAdjusted = chosen.autoAdjusted();
        return activeQuality;
    }

    /**
     * Pure, read-only quality estimate for preloading the next track.
     * NEVER modifies manualLockedSongId, activeQuality, autoAdjusted, or rebuffer stats of the current track.
     */
    String peekQualityForNextTrack(String nextSongId, String preferred, List<String> available,
                                   String policy, boolean metered, boolean inTogether, long nowMs) {
        return peekQualityForNextTrack(nextSongId, preferred, available, 0L, policy, metered, inTogether, nowMs);
    }

    String peekQualityForNextTrack(String nextSongId, String preferred, List<String> available, long sourceBitrateBps,
                                   String policy, boolean metered, boolean inTogether, long nowMs) {
        return computeNextSelection(preferred, available, sourceBitrateBps, policy, metered, inTogether, nowMs).quality();
    }

    /** Selects & commits the starting quality for a new track without modifying user's preferred setting. */
    String selectForNewTrack(String songId, String preferred, List<String> available,
                             String policy, boolean metered, boolean inTogether, long nowMs) {
        return selectForNewTrack(songId, preferred, available, 0L, policy, metered, inTogether, nowMs);
    }

    String selectForNewTrack(String songId, String preferred, List<String> available, long sourceBitrateBps,
                             String policy, boolean metered, boolean inTogether, long nowMs) {
        lowThroughputStreak = 0;
        activeRebufferStartMs = -1L;
        if (!manualLockedSongId.equals(songId)) manualLockedSongId = "";
        Selection chosen = computeNextSelection(preferred, available, sourceBitrateBps, policy, metered, inTogether, nowMs);
        activeQuality = chosen.quality();
        autoAdjusted = chosen.autoAdjusted();
        return activeQuality;
    }

    private Selection computeNextSelection(String preferred, List<String> available, long sourceBitrateBps,
                                           String policy, boolean metered, boolean inTogether, long nowMs) {
        String pref = normalize(preferred);
        boolean metadataKnown = available != null && !available.isEmpty();
        List<String> pool = metadataKnown ? available : CONSERVATIVE_FALLBACK;
        // When /api/song_info/{id} is still loading (metadataKnown == false), preserve user's preferred
        // quality (e.g. lossless / hires) rather than escalating up to original; /api/stream safely
        // falls back and reports X-MusicCloud-Quality if the track does not support that tier.
        String resolvedPref = (!metadataKnown || pool.contains(pref)) ? pref : "original";
        long prefBps = effectiveBitrateBps(resolvedPref, sourceBitrateBps);

        if (POLICY_LOCKED.equals(policy)) {
            return new Selection(resolvedPref, false);
        }
        if (POLICY_SMOOTH.equals(policy) && (metered || inTogether)) {
            String target = pool.contains("high") ? "high" : pool.contains("standard") ? "standard" : resolvedPref;
            if (effectiveBitrateBps(target, sourceBitrateBps) < prefBps) {
                return new Selection(target, !target.equals(resolvedPref));
            }
            return new Selection(resolvedPref, false);
        }
        // Gradual next-track recovery after a previous weak-network auto-downgrade.
        if (autoAdjusted && lastDowngradeAtMs >= 0 && effectiveBitrateBps(activeQuality, sourceBitrateBps) < prefBps) {
            boolean cooled = nowMs - lastDowngradeAtMs >= RECOVERY_COOLDOWN_MS;
            boolean stable = countRebuffersReadOnly(nowMs) == 0;
            List<String> recoveryPool = (!metadataKnown && !pool.contains(resolvedPref))
                    ? poolWithPreferred(pool, resolvedPref) : pool;
            String steppedUp = stepUpOnce(activeQuality, resolvedPref, recoveryPool, sourceBitrateBps);
            long neededBps = effectiveBitrateBps(steppedUp, sourceBitrateBps);
            boolean bandwidthOk = rollingThroughputBps <= 0 || rollingThroughputBps >= Math.round(neededBps * 1.25);
            if (cooled && stable && bandwidthOk) {
                return new Selection(steppedUp, !steppedUp.equals(resolvedPref));
            }
            if (!metadataKnown || pool.contains(activeQuality)) {
                return new Selection(activeQuality, !activeQuality.equals(resolvedPref));
            }
        }
        return new Selection(resolvedPref, false);
    }

    private static List<String> poolWithPreferred(List<String> base, String preferred) {
        java.util.ArrayList<String> merged = new java.util.ArrayList<>(LADDER.size());
        for (String tier : LADDER) {
            if (base.contains(tier) || tier.equals(preferred)) merged.add(tier);
        }
        return merged;
    }

    private int countRebuffersReadOnly(long nowMs) {
        int count = 0;
        for (RebufferEvent e : rebuffers) {
            if (nowMs - e.endAtMs <= REBUFFER_WINDOW_MS) count++;
        }
        if (activeRebufferStartMs >= 0 && nowMs - activeRebufferStartMs >= 250L) count++;
        return count;
    }

    /**
     * Evaluates whether the current track should temporarily step down by ONE tier to a
     * strictly lower estimated bitrate available on this song.
     */
    String evaluateDowngrade(String songId, String currentQuality, List<String> available,
                             long bufferedAheadMs, long initialBufferingMs, boolean isBuffering,
                             String policy, long nowMs) {
        return evaluateDowngrade(songId, currentQuality, available, 0L,
                bufferedAheadMs, initialBufferingMs, isBuffering, policy, nowMs);
    }

    String evaluateDowngrade(String songId, String currentQuality, List<String> available, long sourceBitrateBps,
                             long bufferedAheadMs, long initialBufferingMs, boolean isBuffering,
                             String policy, long nowMs) {
        if (POLICY_LOCKED.equals(policy)) return null;
        if (songId != null && songId.equals(manualLockedSongId)) return null;
        if (lastDowngradeAtMs >= 0 && nowMs - lastDowngradeAtMs < DOWNGRADE_COOLDOWN_MS) return null;

        String current = normalize(currentQuality);
        List<String> pool = (available == null || available.isEmpty()) ? CONSERVATIVE_FALLBACK : available;
        String lower = stepDownOnce(current, pool, sourceBitrateBps);
        if (lower == null) return null;

        int rebufCount = recentRebufferCount(nowMs);
        long rebufMs = recentRebufferDurationMs(nowMs);
        boolean sustainedRebuffers = rebufCount >= 2 && rebufMs >= 1_800L;
        boolean slowHighBitrateStart = isBuffering
                && isHighBitrateTier(current, sourceBitrateBps)
                && initialBufferingMs >= INITIAL_STALL_THRESHOLD_MS;

        long reqBps = effectiveBitrateBps(current, sourceBitrateBps);
        if (bufferedAheadMs < 2_500L && rollingThroughputBps > 0 && rollingThroughputBps < Math.round(reqBps * 0.72)) {
            lowThroughputStreak++;
        } else {
            lowThroughputStreak = 0;
        }
        boolean starvedBandwidth = lowThroughputStreak >= 2;

        if (!sustainedRebuffers && !slowHighBitrateStart && !starvedBandwidth) {
            return null;
        }
        lastDowngradeAtMs = nowMs;
        lowThroughputStreak = 0;
        activeQuality = lower;
        autoAdjusted = true;
        return lower;
    }

    static String stepDownOnce(String current, List<String> available) {
        return stepDownOnce(current, available, 0L);
    }

    /**
     * Picks the highest-bitrate available quality whose estimated bitrate is STRICTLY LOWER than current.
     * Never selects "hires" as a downgrade target.
     */
    static String stepDownOnce(String current, List<String> available, long sourceBitrateBps) {
        if (available == null || available.isEmpty()) return null;
        String norm = normalize(current);
        long curBps = effectiveBitrateBps(norm, sourceBitrateBps);
        String best = null;
        long bestBps = -1L;
        for (String candidate : LADDER) {
            if (candidate.equals(norm) || "hires".equals(candidate) || !available.contains(candidate)) continue;
            long candBps = effectiveBitrateBps(candidate, sourceBitrateBps);
            if (candBps < curBps && candBps > bestBps) {
                bestBps = candBps;
                best = candidate;
            }
        }
        return best;
    }

    static String stepUpOnce(String current, String preferred, List<String> available) {
        return stepUpOnce(current, preferred, available, 0L);
    }

    static String stepUpOnce(String current, String preferred, List<String> available, long sourceBitrateBps) {
        String normCur = normalize(current);
        String normPref = normalize(preferred);
        if (normCur.equals(normPref)) return normPref;
        if (available == null || available.isEmpty()) return normPref;
        long curBps = effectiveBitrateBps(normCur, sourceBitrateBps);
        long prefBps = effectiveBitrateBps(normPref, sourceBitrateBps);
        if (curBps >= prefBps) return available.contains(normPref) ? normPref : normCur;
        String best = null;
        long bestBps = Long.MAX_VALUE;
        for (String candidate : LADDER) {
            if (candidate.equals(normCur) || !available.contains(candidate)) continue;
            if ("hires".equals(candidate) && !"hires".equals(normPref)) continue;
            long candBps = effectiveBitrateBps(candidate, sourceBitrateBps);
            if (candBps > curBps && candBps <= prefBps) {
                if (candBps < bestBps || (candBps == bestBps && candidate.equals(normPref))) {
                    bestBps = candBps;
                    best = candidate;
                }
            }
        }
        return best != null ? best : (available.contains(normPref) ? normPref : normCur);
    }

    static long requiredBitrateBps(String quality) {
        return effectiveBitrateBps(quality, 0L);
    }

    static long effectiveBitrateBps(String quality, long sourceBitrateBps) {
        return switch (normalize(quality)) {
            case "hires" -> 2_800_000L;
            case "lossless" -> 1_000_000L;
            case "original" -> sourceBitrateBps > 0L ? sourceBitrateBps : 1_000_000L;
            case "high" -> 320_000L;
            case "standard" -> 120_000L;
            default -> 1_000_000L;
        };
    }

    static boolean isHighBitrateTier(String quality) {
        return isHighBitrateTier(quality, 0L);
    }

    static boolean isHighBitrateTier(String quality, long sourceBitrateBps) {
        return effectiveBitrateBps(quality, sourceBitrateBps) >= 1_000_000L;
    }

    static String normalize(String quality) {
        return quality != null && LADDER.contains(quality) ? quality : "original";
    }

    private void pruneRebuffers(long nowMs) {
        while (!rebuffers.isEmpty() && nowMs - rebuffers.peekFirst().endAtMs > REBUFFER_WINDOW_MS) {
            rebuffers.removeFirst();
        }
    }
}
