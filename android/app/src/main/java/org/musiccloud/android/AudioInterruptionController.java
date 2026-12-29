package org.musiccloud.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;

import androidx.core.content.ContextCompat;

/**
 * Single owner of Android AudioFocus, ACTION_AUDIO_BECOMING_NOISY, and AudioDeviceCallback.
 * Requires zero sensitive permissions (no READ_PHONE_STATE or BLUETOOTH_CONNECT).
 */
final class AudioInterruptionController implements AutoCloseable {
    static final long RECONNECT_DEBOUNCE_MS = 300L;

    interface Callback {
        void onFocusLossTransient(boolean viaExternalSink);
        void onFocusLossPermanent();
        void onFocusGain(boolean hasExternalSinkNow);
        void onDuckScaleChanged(float scale);
        void onExternalSinkLost();
        void onExternalSinkReconnected();
    }

    enum FocusState { NONE, GRANTED, DUCKED, WAITING_DELAYED, LOST_TRANSIENT }

    private final Context context;
    private final AudioManager audioManager;
    private final Handler main;
    private final Callback callback;
    private final AudioFocusRequest focusRequest;
    private FocusState focusState = FocusState.NONE;
    private boolean closed;
    private Runnable pendingReconnect;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (closed || !AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) return;
            cancelPendingReconnect();
            callback.onExternalSinkLost();
        }
    };

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            if (closed || !containsExternalMediaSink(removedDevices)) return;
            cancelPendingReconnect();
            // If another external media headset is still active (e.g. wired + BT switch), do not interrupt.
            if (!hasExternalMediaSink()) {
                callback.onExternalSinkLost();
            }
        }

        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            if (closed || !containsExternalMediaSink(addedDevices)) return;
            cancelPendingReconnect();
            Runnable task = () -> {
                pendingReconnect = null;
                if (!closed && hasExternalMediaSink()) {
                    callback.onExternalSinkReconnected();
                }
            };
            pendingReconnect = task;
            main.postDelayed(task, RECONNECT_DEBOUNCE_MS);
        }
    };

    AudioInterruptionController(Context context, Handler main, Callback callback) {
        this.context = context.getApplicationContext();
        this.audioManager = this.context.getSystemService(AudioManager.class);
        this.main = main;
        this.callback = callback;

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(this::handleFocusChange, main)
                .build();

        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        ContextCompat.registerReceiver(this.context, noisyReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        if (audioManager != null) {
            audioManager.registerAudioDeviceCallback(deviceCallback, main);
        }
    }

    static boolean isExternalMediaSinkType(int type) {
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY
                || type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || type == AudioDeviceInfo.TYPE_HEARING_AID) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) {
            return true;
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && type == AudioDeviceInfo.TYPE_BLE_BROADCAST;
    }

    private static boolean containsExternalMediaSink(AudioDeviceInfo[] devices) {
        if (devices == null) return false;
        for (AudioDeviceInfo info : devices) {
            if (info != null && info.isSink() && isExternalMediaSinkType(info.getType())) {
                return true;
            }
        }
        return false;
    }

    boolean hasExternalMediaSink() {
        if (audioManager == null) return false;
        return containsExternalMediaSink(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
    }

    boolean isInCallOrCommunicationMode() {
        if (audioManager == null) return false;
        int mode = audioManager.getMode();
        if (mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_RINGTONE) {
            return true;
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING;
    }

    FocusState focusState() { return focusState; }

    int requestFocus() {
        if (closed) return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        // Already holding audio focus (full or ducked): never re-request on periodic sync ticks
        // and never reset an active duck until AUDIOFOCUS_GAIN is explicitly delivered.
        if (focusState == FocusState.GRANTED || focusState == FocusState.DUCKED) {
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        if (focusState == FocusState.WAITING_DELAYED) {
            return AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
        }
        if (focusState == FocusState.LOST_TRANSIENT) {
            return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        }
        if (audioManager == null) {
            focusState = FocusState.GRANTED;
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        int result = audioManager.requestAudioFocus(focusRequest);
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusState = FocusState.GRANTED;
        } else if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            focusState = FocusState.WAITING_DELAYED;
        }
        return result;
    }

    void abandonFocus() {
        boolean wasDucked = (focusState == FocusState.DUCKED);
        boolean hadRequest = (focusState != FocusState.NONE);
        focusState = FocusState.NONE;
        if (wasDucked) {
            callback.onDuckScaleChanged(1f);
        }
        if (hadRequest && audioManager != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
    }

    private void handleFocusChange(int focusChange) {
        if (closed) return;
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_GAIN -> {
                boolean wasDucked = (focusState == FocusState.DUCKED);
                focusState = FocusState.GRANTED;
                if (wasDucked) {
                    callback.onDuckScaleChanged(1f);
                }
                callback.onFocusGain(hasExternalMediaSink());
            }
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                boolean wasDucked = (focusState == FocusState.DUCKED);
                focusState = FocusState.LOST_TRANSIENT;
                if (wasDucked) {
                    callback.onDuckScaleChanged(1f);
                }
                callback.onFocusLossTransient(hasExternalMediaSink());
            }
            case AudioManager.AUDIOFOCUS_LOSS -> {
                abandonFocus();
                callback.onFocusLossPermanent();
            }
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (focusState != FocusState.DUCKED) {
                    focusState = FocusState.DUCKED;
                    callback.onDuckScaleChanged(0.25f);
                }
            }
            default -> { }
        }
    }

    private void cancelPendingReconnect() {
        if (pendingReconnect != null) {
            main.removeCallbacks(pendingReconnect);
            pendingReconnect = null;
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        cancelPendingReconnect();
        abandonFocus();
        try { context.unregisterReceiver(noisyReceiver); }
        catch (IllegalArgumentException ignored) { }
        if (audioManager != null) {
            audioManager.unregisterAudioDeviceCallback(deviceCallback);
        }
    }
}
