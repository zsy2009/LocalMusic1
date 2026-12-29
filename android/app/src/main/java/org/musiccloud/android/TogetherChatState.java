package org.musiccloud.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * In-memory, account+room-scoped chat outbox & draft manager (P0-06 & P1-04).
 * Survives tab switches, dialog dismiss/reopen, track changes, reconnects, and Activity recreation
 * without writing plaintext chat drafts to disk.
 */
final class TogetherChatState {
    static final long SEND_TIMEOUT_MS = 6_000L;
    static final long RATE_LIMIT_COOLDOWN_MS = 2_000L;

    enum Status { SENDING, RETRYING, SENT, FAILED }

    static final class OutboxEntry {
        final String clientId;
        final String requestId;
        final String kind; // CHAT or EMOJI
        final String text;
        final long createdAtMs;
        Status status;
        String errorReason;
        long sentAtMs;
        long retryAllowedAtMs;

        OutboxEntry(String clientId, String requestId, String kind, String text, long nowMs) {
            this.clientId = clientId;
            this.requestId = requestId;
            this.kind = kind;
            this.text = text;
            this.createdAtMs = nowMs;
            this.sentAtMs = nowMs;
            this.status = Status.SENDING;
            this.errorReason = "";
        }
    }

    private long boundUid;
    private String boundRoomId = "";
    private String draftText = "";
    private int draftSelStart;
    private int draftSelEnd;
    private final List<OutboxEntry> outbox = new ArrayList<>();
    private final Set<String> confirmedClientIds = new HashSet<>();
    private int version;

    int version() { return version; }

    void bind(long uid, String roomId) {
        String normalizedRoom = roomId == null ? "" : roomId;
        if (uid == boundUid && normalizedRoom.equals(boundRoomId)) return;
        clearAll();
        boundUid = uid;
        boundRoomId = normalizedRoom;
    }

    void clearAll() {
        boundUid = 0L;
        boundRoomId = "";
        draftText = "";
        draftSelStart = draftSelEnd = 0;
        outbox.clear();
        confirmedClientIds.clear();
        version++;
    }

    boolean matches(long uid, String roomId) {
        return uid > 0 && uid == boundUid && roomId != null && !roomId.isEmpty() && roomId.equals(boundRoomId);
    }

    void saveDraft(long uid, String roomId, String text, int selStart, int selEnd) {
        if (!matches(uid, roomId)) return;
        String safe = text == null ? "" : text;
        draftText = safe;
        int len = safe.length();
        draftSelStart = Math.max(0, Math.min(len, selStart));
        draftSelEnd = Math.max(draftSelStart, Math.min(len, selEnd));
    }

    void clearDraft() {
        draftText = "";
        draftSelStart = draftSelEnd = 0;
    }

    String draftText(long uid, String roomId) {
        return matches(uid, roomId) ? draftText : "";
    }

    int draftSelectionStart(long uid, String roomId) {
        return matches(uid, roomId) ? Math.min(draftSelStart, draftText.length()) : 0;
    }

    int draftSelectionEnd(long uid, String roomId) {
        return matches(uid, roomId) ? Math.min(draftSelEnd, draftText.length()) : 0;
    }

    OutboxEntry enqueue(String kind, String text, long nowMs) {
        String id = UUID.randomUUID().toString();
        OutboxEntry entry = new OutboxEntry(id, id, kind, text, nowMs);
        outbox.add(entry);
        clearDraft();
        version++;
        return entry;
    }

    List<OutboxEntry> entries() {
        return Collections.unmodifiableList(outbox);
    }

    boolean wasConfirmed(String clientId) {
        return clientId != null && !clientId.isEmpty() && confirmedClientIds.contains(clientId);
    }

    OutboxEntry findByClientId(String clientId) {
        for (OutboxEntry entry : outbox) {
            if (entry.clientId.equals(clientId)) return entry;
        }
        return null;
    }

    boolean markRetrying(String clientId, long nowMs) {
        OutboxEntry entry = findByClientId(clientId);
        if (entry == null || entry.status != Status.FAILED) return false;
        if (nowMs < entry.retryAllowedAtMs) return false;
        entry.status = Status.RETRYING;
        entry.sentAtMs = nowMs;
        entry.errorReason = "";
        version++;
        return true;
    }

    boolean markFailed(String requestOrClientId, String reason, long cooldownMs, long nowMs) {
        for (OutboxEntry entry : outbox) {
            if (entry.requestId.equals(requestOrClientId) || entry.clientId.equals(requestOrClientId)) {
                entry.status = Status.FAILED;
                entry.errorReason = reason == null ? "发送失败" : reason;
                entry.retryAllowedAtMs = cooldownMs > 0 ? nowMs + cooldownMs : 0L;
                version++;
                return true;
            }
        }
        return false;
    }

    boolean remove(String clientId) {
        Iterator<OutboxEntry> it = outbox.iterator();
        while (it.hasNext()) {
            if (it.next().clientId.equals(clientId)) {
                it.remove();
                version++;
                return true;
            }
        }
        return false;
    }

    /** Reconciles pending outbox items against authoritative STATE events and request_id acks. */
    boolean reconcile(JSONObject state, String ackRequestId) {
        if (outbox.isEmpty()) return false;
        Set<String> serverClientIds = new HashSet<>();
        JSONArray events = state == null ? null : state.optJSONArray("events");
        if (events != null) {
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String cid = e.optString("client_id", "");
                if (!cid.isEmpty() && e.optLong("user_id") == boundUid) {
                    serverClientIds.add(cid);
                }
            }
        }
        boolean changed = false;
        Iterator<OutboxEntry> it = outbox.iterator();
        while (it.hasNext()) {
            OutboxEntry entry = it.next();
            boolean matchedByClientId = serverClientIds.contains(entry.clientId);
            boolean matchedByRequestId = ackRequestId != null && !ackRequestId.isEmpty()
                    && ackRequestId.equals(entry.requestId);
            if (matchedByClientId || matchedByRequestId) {
                confirmedClientIds.add(entry.clientId);
                it.remove();
                changed = true;
            }
        }
        if (changed) version++;
        return changed;
    }

    /** Marks timed-out SENDING / RETRYING entries as FAILED without automatic infinite retries. */
    boolean expireTimedOut(long nowMs) {
        boolean changed = false;
        for (OutboxEntry entry : outbox) {
            if ((entry.status == Status.SENDING || entry.status == Status.RETRYING)
                    && nowMs - entry.sentAtMs >= SEND_TIMEOUT_MS) {
                entry.status = Status.FAILED;
                entry.errorReason = "网络超时，未确认送达";
                entry.retryAllowedAtMs = 0L;
                changed = true;
            }
        }
        if (changed) version++;
        return changed;
    }

    /** Handles server REJECT mapped to a specific chat message. */
    boolean onReject(String requestId, String code, long nowMs) {
        if (requestId == null || requestId.isEmpty()) return false;
        String reason = switch (code) {
            case "CHAT_LIMIT" -> "发送过快，请稍后重试";
            case "CHAT_DISABLED" -> "房主已关闭聊天";
            case "NO_PERMISSION" -> "当前角色无法发送消息";
            case "BAD_REQUEST" -> "消息内容不符合要求";
            default -> "发送失败（" + code + "）";
        };
        long cooldown = "CHAT_LIMIT".equals(code) ? RATE_LIMIT_COOLDOWN_MS : 0L;
        return markFailed(requestId, reason, cooldown, nowMs);
    }

    static String failureCodeToShortLabel(String code) {
        return switch (code) {
            case "CHAT_LIMIT" -> "每 5 秒最多发 4 条，请稍后再试";
            case "CHAT_DISABLED" -> "房主已关闭聊天";
            default -> "消息发送失败";
        };
    }
}
