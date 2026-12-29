package org.musiccloud.android;

import java.util.EnumSet;

/**
 * Unified, pure-Java local playback blocker state machine (P0-07..P0-10).
 * Every blocker is added and cleared independently so recovering from one event
 * (e.g., a phone call ending) never accidentally cancels another active protection
 * (e.g., unplugged headphones or explicit user pause).
 */
final class LocalPlaybackGate {
    static final long OUTPUT_RECONNECT_WINDOW_MS = 10L * 60_000L;

    enum Blocker {
        USER_PAUSED,
        LOCAL_AWAY,
        AUDIO_FOCUS_TRANSIENT,
        AUDIO_FOCUS_PERMANENT,
        OUTPUT_DEVICE_LOST,
        WAITING_FOR_SYNC,
        PLAYBACK_ERROR,
        QUEUE_EMPTY,
        SESSION_ENDED
    }

    record HeadingStatus(String baseTitle, String suffix) {
        String fullText() { return baseTitle + suffix; }
    }

    private static final EnumSet<Blocker> ROOM_BLOCKERS = EnumSet.of(
            Blocker.LOCAL_AWAY,
            Blocker.WAITING_FOR_SYNC,
            Blocker.QUEUE_EMPTY,
            Blocker.PLAYBACK_ERROR
    );

    private final EnumSet<Blocker> blockers = EnumSet.noneOf(Blocker.class);
    private long sessionEpoch = 1L;
    private String trackInstanceId = "";
    private boolean wasListeningBeforeFocusLoss;
    private boolean listeningViaExternalSinkBeforeFocusLoss;
    private boolean wasListeningBeforeOutputLoss;
    private long outputLostAtMs = -1L;

    long epoch() { return sessionEpoch; }

    boolean isCurrentEpoch(long expectedEpoch) { return expectedEpoch == sessionEpoch; }

    boolean hasDeviceInterruption() {
        return blockers.contains(Blocker.AUDIO_FOCUS_TRANSIENT)
                || blockers.contains(Blocker.AUDIO_FOCUS_PERMANENT)
                || blockers.contains(Blocker.OUTPUT_DEVICE_LOST);
    }

    void clearAutoResumeFlags() {
        wasListeningBeforeFocusLoss = false;
        listeningViaExternalSinkBeforeFocusLoss = false;
        wasListeningBeforeOutputLoss = false;
        outputLostAtMs = -1L;
    }

    /** Full hard reset (used by unit tests and service teardown). */
    long advanceEpoch() {
        sessionEpoch++;
        trackInstanceId = "";
        clearAutoResumeFlags();
        blockers.clear();
        return sessionEpoch;
    }

    /**
     * Transition into a Together room: advances session epoch and clears room-scoped blockers,
     * while preserving active physical device blockers (headset disconnected, phone call, focus loss).
     */
    long onEnterRoomSession() {
        sessionEpoch++;
        trackInstanceId = "";
        blockers.removeAll(ROOM_BLOCKERS);
        blockers.remove(Blocker.SESSION_ENDED);
        if (!blockers.contains(Blocker.AUDIO_FOCUS_TRANSIENT)) {
            blockers.remove(Blocker.USER_PAUSED);
        }
        return sessionEpoch;
    }

    /**
     * Transition out of a Together room (leave / close / kick / disconnect): advances session epoch
     * and clears room-scoped blockers while preserving active device/interruption blockers and
     * call-time manual pause so personal playback never unexpectedly blasts audio mid-call or on speaker.
     */
    long onExitRoomSession() {
        sessionEpoch++;
        trackInstanceId = "";
        blockers.removeAll(ROOM_BLOCKERS);
        if (!hasDeviceInterruption()) {
            blockers.remove(Blocker.USER_PAUSED);
        }
        return sessionEpoch;
    }

    /**
     * Account switch: invalidates prior auto-resume flags and clears room blockers,
     * while keeping active physical device blockers (call / headset unplugged / permanent focus loss).
     */
    long onAccountChanged() {
        sessionEpoch++;
        trackInstanceId = "";
        blockers.removeAll(ROOM_BLOCKERS);
        blockers.remove(Blocker.USER_PAUSED);
        clearAutoResumeFlags();
        return sessionEpoch;
    }

    void markSessionEnded() {
        advanceEpoch();
        blockers.add(Blocker.SESSION_ENDED);
    }

    void resetForActiveSession() {
        onEnterRoomSession();
    }

    String trackInstanceId() { return trackInstanceId; }

    void setTrackInstance(String playbackId) {
        trackInstanceId = playbackId == null ? "" : playbackId;
        blockers.remove(Blocker.PLAYBACK_ERROR);
    }

    void addBlocker(Blocker blocker) { blockers.add(blocker); }

    void clearBlocker(Blocker blocker) { blockers.remove(blocker); }

    boolean hasBlocker(Blocker blocker) { return blockers.contains(blocker); }

    EnumSet<Blocker> blockersSnapshot() {
        return blockers.isEmpty() ? EnumSet.noneOf(Blocker.class) : EnumSet.copyOf(blockers);
    }

    boolean hasLocalInterruptionOrPause() {
        return blockers.contains(Blocker.USER_PAUSED)
                || blockers.contains(Blocker.LOCAL_AWAY)
                || blockers.contains(Blocker.AUDIO_FOCUS_TRANSIENT)
                || blockers.contains(Blocker.AUDIO_FOCUS_PERMANENT)
                || blockers.contains(Blocker.OUTPUT_DEVICE_LOST)
                || blockers.contains(Blocker.SESSION_ENDED);
    }

    /** Whether this client should report standby so it does not block room pre-buffering. */
    boolean isStandbyForPrebuffer() {
        return hasLocalInterruptionOrPause();
    }

    /** Unified gate checked by every code path before emitting sound or requesting focus. */
    boolean canEmitAudio(boolean authoritativeWantsPlay) {
        return authoritativeWantsPlay && blockers.isEmpty();
    }

    /** True only when focus may be requested without fighting calls, unplugged headsets, or pauses. */
    boolean canRequestAudioFocus(boolean authoritativeWantsPlay) {
        return canEmitAudio(authoritativeWantsPlay);
    }

    void setWaitingForSync(boolean waiting) {
        if (waiting) blockers.add(Blocker.WAITING_FOR_SYNC);
        else blockers.remove(Blocker.WAITING_FOR_SYNC);
    }

    void setQueueEmpty(boolean empty) {
        if (empty) blockers.add(Blocker.QUEUE_EMPTY);
        else blockers.remove(Blocker.QUEUE_EMPTY);
    }

    void setPlaybackError(boolean error) {
        if (error) blockers.add(Blocker.PLAYBACK_ERROR);
        else blockers.remove(Blocker.PLAYBACK_ERROR);
    }

    void onUserLocalPause() {
        blockers.add(Blocker.USER_PAUSED);
        wasListeningBeforeFocusLoss = false;
        listeningViaExternalSinkBeforeFocusLoss = false;
        wasListeningBeforeOutputLoss = false;
    }

    void onUserLocalAway(boolean away) {
        if (away) {
            blockers.add(Blocker.LOCAL_AWAY);
            wasListeningBeforeFocusLoss = false;
            listeningViaExternalSinkBeforeFocusLoss = false;
            wasListeningBeforeOutputLoss = false;
        } else {
            blockers.remove(Blocker.LOCAL_AWAY);
        }
    }

    /** Explicit user resume (Play tap or Resume button) clears user/output/permanent-focus blocks. */
    void onExplicitUserResume() {
        blockers.remove(Blocker.USER_PAUSED);
        blockers.remove(Blocker.LOCAL_AWAY);
        blockers.remove(Blocker.OUTPUT_DEVICE_LOST);
        blockers.remove(Blocker.AUDIO_FOCUS_PERMANENT);
        blockers.remove(Blocker.PLAYBACK_ERROR);
        wasListeningBeforeFocusLoss = false;
        listeningViaExternalSinkBeforeFocusLoss = false;
        wasListeningBeforeOutputLoss = false;
        outputLostAtMs = -1L;
    }

    void onTransientFocusLoss(boolean currentlyEmittingOrScheduled, boolean viaExternalSink) {
        boolean eligible = currentlyEmittingOrScheduled
                && !blockers.contains(Blocker.USER_PAUSED)
                && !blockers.contains(Blocker.LOCAL_AWAY)
                && !blockers.contains(Blocker.OUTPUT_DEVICE_LOST)
                && !blockers.contains(Blocker.AUDIO_FOCUS_PERMANENT)
                && !blockers.contains(Blocker.SESSION_ENDED);
        if (eligible) {
            wasListeningBeforeFocusLoss = true;
            if (viaExternalSink) listeningViaExternalSinkBeforeFocusLoss = true;
        }
        blockers.add(Blocker.AUDIO_FOCUS_TRANSIENT);
    }

    void onDelayedFocusPending(boolean currentlyDesired, boolean viaExternalSink) {
        onTransientFocusLoss(currentlyDesired, viaExternalSink);
    }

    void onPermanentFocusLoss() {
        wasListeningBeforeFocusLoss = false;
        listeningViaExternalSinkBeforeFocusLoss = false;
        blockers.remove(Blocker.AUDIO_FOCUS_TRANSIENT);
        blockers.add(Blocker.AUDIO_FOCUS_PERMANENT);
    }

    /**
     * Releases ONLY transient audio focus loss. Never clears OUTPUT_DEVICE_LOST, USER_PAUSED,
     * LOCAL_AWAY, or AUDIO_FOCUS_PERMANENT. If the headset disappeared during the interruption,
     * locks OUTPUT_DEVICE_LOST to guarantee zero unexpected speaker playback.
     */
    boolean onAudioFocusGain(boolean autoResumeAfterInterruption, boolean pauseOnNoisy,
                             boolean hasExternalSinkNow, long nowMs) {
        if (!blockers.remove(Blocker.AUDIO_FOCUS_TRANSIENT)) {
            return false;
        }
        boolean shouldResume = wasListeningBeforeFocusLoss;
        boolean hadExternalSink = listeningViaExternalSinkBeforeFocusLoss;
        wasListeningBeforeFocusLoss = false;
        listeningViaExternalSinkBeforeFocusLoss = false;

        if (hadExternalSink && !hasExternalSinkNow && pauseOnNoisy) {
            blockers.add(Blocker.OUTPUT_DEVICE_LOST);
            wasListeningBeforeOutputLoss = shouldResume;
            outputLostAtMs = nowMs;
            return false;
        }
        if (!shouldResume || !autoResumeAfterInterruption) {
            if (!blockers.contains(Blocker.LOCAL_AWAY) && !blockers.contains(Blocker.OUTPUT_DEVICE_LOST)) {
                blockers.add(Blocker.USER_PAUSED);
            }
            return false;
        }
        return blockers.isEmpty();
    }

    void onOutputDeviceLost(boolean pauseOnNoisy, boolean currentlyActiveOrScheduled, long nowMs) {
        if (!pauseOnNoisy || blockers.contains(Blocker.SESSION_ENDED)) return;
        boolean alreadyLost = blockers.contains(Blocker.OUTPUT_DEVICE_LOST);
        boolean eligibleForAutoResume = (currentlyActiveOrScheduled
                || (blockers.contains(Blocker.AUDIO_FOCUS_TRANSIENT) && wasListeningBeforeFocusLoss))
                && !blockers.contains(Blocker.USER_PAUSED)
                && !blockers.contains(Blocker.LOCAL_AWAY)
                && !blockers.contains(Blocker.AUDIO_FOCUS_PERMANENT);
        blockers.add(Blocker.OUTPUT_DEVICE_LOST);
        if (eligibleForAutoResume) {
            wasListeningBeforeOutputLoss = true;
            outputLostAtMs = nowMs;
        } else if (!alreadyLost) {
            wasListeningBeforeOutputLoss = false;
            outputLostAtMs = -1L;
        }
    }

    /**
     * Only auto-resumes on headset reconnect when explicitly enabled in settings and ALL safety
     * preconditions hold simultaneously.
     */
    boolean onOutputDeviceReconnected(boolean autoResumeReconnect, long nowMs, boolean inCallOrNonNormalMode) {
        if (!autoResumeReconnect) return false;
        if (!blockers.contains(Blocker.OUTPUT_DEVICE_LOST)) return false;
        if (!wasListeningBeforeOutputLoss) return false;
        if (outputLostAtMs < 0 || nowMs < outputLostAtMs || nowMs - outputLostAtMs > OUTPUT_RECONNECT_WINDOW_MS) {
            return false;
        }
        if (inCallOrNonNormalMode) return false;
        if (blockers.contains(Blocker.USER_PAUSED)
                || blockers.contains(Blocker.LOCAL_AWAY)
                || blockers.contains(Blocker.AUDIO_FOCUS_TRANSIENT)
                || blockers.contains(Blocker.AUDIO_FOCUS_PERMANENT)
                || blockers.contains(Blocker.SESSION_ENDED)) {
            return false;
        }
        blockers.remove(Blocker.OUTPUT_DEVICE_LOST);
        wasListeningBeforeOutputLoss = false;
        outputLostAtMs = -1L;
        return blockers.isEmpty()
                || blockers.equals(EnumSet.of(Blocker.QUEUE_EMPTY))
                || blockers.equals(EnumSet.of(Blocker.WAITING_FOR_SYNC));
    }

    /** Single prioritized heading status so multiple labels never stack in the player header. */
    HeadingStatus headingStatus(boolean togetherActive, boolean roomWantsPlay, boolean disconnected,
                                boolean reconnecting, boolean buffering, boolean resyncing,
                                boolean localReadyWaitingRoom) {
        if (togetherActive && blockers.contains(Blocker.QUEUE_EMPTY)) {
            return new HeadingStatus("一起听", " · 等待点歌");
        }
        if (togetherActive && disconnected) {
            return new HeadingStatus("正在播放", " · 连接中断");
        }
        if (togetherActive && reconnecting) {
            return new HeadingStatus("正在播放", " · 正在重连");
        }
        if (blockers.contains(Blocker.OUTPUT_DEVICE_LOST)) {
            return new HeadingStatus("已暂停", " · 耳机已断开");
        }
        if (blockers.contains(Blocker.AUDIO_FOCUS_TRANSIENT) || blockers.contains(Blocker.AUDIO_FOCUS_PERMANENT)) {
            return new HeadingStatus("已暂停", " · 音频被占用");
        }
        if (togetherActive && (blockers.contains(Blocker.LOCAL_AWAY)
                || (roomWantsPlay && blockers.contains(Blocker.USER_PAUSED)))) {
            return new HeadingStatus("已暂停", " · 等待重新收听");
        }
        if (resyncing) {
            return new HeadingStatus("正在播放", " · 正在重新同步");
        }
        if (buffering) {
            return new HeadingStatus("正在播放", " · 正在缓冲");
        }
        if (togetherActive && localReadyWaitingRoom) {
            return new HeadingStatus("正在播放", " · 等待同步");
        }
        return new HeadingStatus("正在播放", "");
    }
}
