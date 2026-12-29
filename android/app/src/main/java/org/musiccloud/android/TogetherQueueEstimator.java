package org.musiccloud.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified queue position, ETA estimator, and duplicate-song lookup (P1-05 & P1-06).
 * Computes prefix durations once per queue revision so large (200+) queues never recompute every second.
 */
final class TogetherQueueEstimator {
    private static final long PREBUFFER_OVERHEAD_MS = 1_000L;

    record WaitInfo(int aheadCount, long estimatedWaitMs, boolean timeReliable) {
        String positionLabel() {
            if (aheadCount < 0) return "";
            if (aheadCount == 0) return "下一首";
            return "前面还有 " + aheadCount + " 首";
        }

        String formattedEta() {
            if (!timeReliable || estimatedWaitMs < 0) return "";
            if (estimatedWaitMs < 20_000L) return "即将播放";
            if (estimatedWaitMs < 60_000L) return "预计不到 1 分钟";
            long minutes = Math.max(1L, Math.round(estimatedWaitMs / 60_000.0));
            if (minutes < 60L) return "预计 " + minutes + " 分钟后";
            long hours = minutes / 60L;
            long rem = minutes % 60L;
            return rem == 0L
                    ? "预计 " + hours + " 小时后"
                    : "预计 " + hours + " 小时 " + rem + " 分后";
        }
    }

    record DuplicateMatch(boolean isCurrent, String entryId, long songId, String requester,
                          long requesterId, int aheadCount, int totalPendingMatches) { }

    static final class Snapshot {
        final Map<String, WaitInfo> byEntryId;
        final boolean deterministic;
        final boolean activePlaying;

        Snapshot(Map<String, WaitInfo> byEntryId, boolean deterministic, boolean activePlaying) {
            this.byEntryId = byEntryId;
            this.deterministic = deterministic;
            this.activePlaying = activePlaying;
        }

        WaitInfo get(String entryId) { return byEntryId.get(entryId); }
    }

    static boolean isOrderDeterministic(JSONObject state) {
        if (state == null) return false;
        String preset = state.optString("preset", "host");
        if (!"radio".equals(preset)) return true;
        String mode = state.optString("mode", "order");
        return "order".equals(mode) || "loop".equals(mode);
    }

    static Snapshot compute(JSONObject state, long currentProgressMs, long startDelayMs) {
        Map<String, WaitInfo> result = new HashMap<>();
        if (state == null) return new Snapshot(result, false, false);
        JSONArray queue = state.optJSONArray("queue");
        if (queue == null || queue.length() == 0) return new Snapshot(result, false, false);

        JSONObject current = state.optJSONObject("current");
        String currentEntryId = current == null ? "" : current.optString("entry_id");
        boolean activePlaying = state.optBoolean("playing") || !state.isNull("start_at_ms");
        boolean deterministic = isOrderDeterministic(state);
        double rate = Math.max(0.5, state.optDouble("playback_rate", 1.0));

        int curIndex = -1;
        for (int i = 0; i < queue.length(); i++) {
            JSONObject e = queue.optJSONObject(i);
            if (e != null && !currentEntryId.isEmpty() && currentEntryId.equals(e.optString("entry_id"))) {
                curIndex = i;
                break;
            }
        }

        // Build ordered pending entries in playback order (excluding current).
        List<JSONObject> pendingOrder = new ArrayList<>(queue.length());
        String preset = state.optString("preset", "host");
        String mode = state.optString("mode", "order");
        if (!"radio".equals(preset) || curIndex < 0) {
            for (int i = 0; i < queue.length(); i++) {
                JSONObject e = queue.optJSONObject(i);
                if (e == null) continue;
                if (i == curIndex) continue;
                pendingOrder.add(e);
            }
        } else {
            for (int i = curIndex + 1; i < queue.length(); i++) {
                JSONObject e = queue.optJSONObject(i);
                if (e != null) pendingOrder.add(e);
            }
            if ("loop".equals(mode)) {
                for (int i = 0; i < curIndex; i++) {
                    JSONObject e = queue.optJSONObject(i);
                    if (e != null) pendingOrder.add(e);
                }
            }
        }

        long currentDuration = current == null ? 0L : current.optLong("duration_ms", 0L);
        boolean durationKnownSoFar = deterministic && activePlaying && current != null && currentDuration > 0L;
        long cumulativeWallMs = 0L;
        if (durationKnownSoFar) {
            long remainingMediaMs = Math.max(0L, currentDuration - Math.max(0L, currentProgressMs));
            cumulativeWallMs = Math.max(0L, startDelayMs) + Math.round(remainingMediaMs / rate) + PREBUFFER_OVERHEAD_MS;
        }

        for (int k = 0; k < pendingOrder.size(); k++) {
            JSONObject entry = pendingOrder.get(k);
            String entryId = entry.optString("entry_id");
            if (entryId.isEmpty()) continue;
            long waitMs = durationKnownSoFar ? cumulativeWallMs : -1L;
            result.put(entryId, new WaitInfo(k, waitMs, durationKnownSoFar));
            long dur = entry.optLong("duration_ms", 0L);
            if (durationKnownSoFar && dur > 0L) {
                cumulativeWallMs += Math.round(dur / rate) + PREBUFFER_OVERHEAD_MS;
            } else {
                durationKnownSoFar = false;
            }
        }
        return new Snapshot(result, deterministic, activePlaying);
    }

    /** Inspects latest room state for duplicate song presence (never counting history). */
    static DuplicateMatch findDuplicate(JSONObject state, long songId) {
        if (state == null || songId <= 0) return null;
        JSONObject current = state.optJSONObject("current");
        String currentEntryId = current == null ? "" : current.optString("entry_id");
        boolean isCurrent = current != null && current.optLong("song_id") == songId;

        JSONArray queue = state.optJSONArray("queue");
        JSONObject firstPending = null;
        int firstPendingAhead = -1;
        int pendingMatches = 0;
        int pendingIndex = 0;
        if (queue != null) {
            for (int i = 0; i < queue.length(); i++) {
                JSONObject e = queue.optJSONObject(i);
                if (e == null) continue;
                String id = e.optString("entry_id");
                if (!currentEntryId.isEmpty() && currentEntryId.equals(id)) continue;
                if (e.optLong("song_id") == songId) {
                    if (firstPending == null) {
                        firstPending = e;
                        firstPendingAhead = pendingIndex;
                    }
                    pendingMatches++;
                }
                pendingIndex++;
            }
        }
        if (firstPending != null) {
            return new DuplicateMatch(false, firstPending.optString("entry_id"), songId,
                    firstPending.optString("name", "成员"), firstPending.optLong("user_id"),
                    firstPendingAhead, pendingMatches);
        }
        if (isCurrent) {
            return new DuplicateMatch(true, currentEntryId, songId,
                    current.optString("name", "成员"), current.optLong("user_id"), -1, 0);
        }
        return null;
    }

    /** Formats server-confirmed feedback after ADD or PLAY_NEXT succeeds. */
    static String formatConfirmedAddFeedback(JSONObject state, long uid, long songId, String op,
                                             long currentProgressMs, long startDelayMs) {
        if (state == null) return "点歌成功";
        JSONObject current = state.optJSONObject("current");
        if (current != null && current.optLong("song_id") == songId && current.optLong("user_id") == uid) {
            JSONArray queue = state.optJSONArray("queue");
            if (queue != null && queue.length() == 1) {
                return "点歌成功 · 即将开始播放";
            }
        }
        JSONArray queue = state.optJSONArray("queue");
        if (queue == null) return "已加入队列";
        String targetEntryId = "";
        if ("PLAY_NEXT".equals(op)) {
            for (int i = 0; i < queue.length(); i++) {
                JSONObject e = queue.optJSONObject(i);
                if (e != null && e.optLong("song_id") == songId && e.optLong("user_id") == uid
                        && (current == null || !e.optString("entry_id").equals(current.optString("entry_id")))) {
                    targetEntryId = e.optString("entry_id");
                    break;
                }
            }
        } else {
            for (int i = queue.length() - 1; i >= 0; i--) {
                JSONObject e = queue.optJSONObject(i);
                if (e != null && e.optLong("song_id") == songId && e.optLong("user_id") == uid
                        && (current == null || !e.optString("entry_id").equals(current.optString("entry_id")))) {
                    targetEntryId = e.optString("entry_id");
                    break;
                }
            }
        }
        if (targetEntryId.isEmpty()) return "已加入队列";
        Snapshot snap = compute(state, currentProgressMs, startDelayMs);
        WaitInfo info = snap.get(targetEntryId);
        if (info == null) return "已加入队列";
        String pos = info.aheadCount() == 0 ? "下一首播放" : "前面还有 " + info.aheadCount() + " 首";
        String eta = info.formattedEta();
        return eta.isEmpty() ? "已加入队列 · " + pos : "点歌成功 · " + pos + " · " + eta;
    }
}
