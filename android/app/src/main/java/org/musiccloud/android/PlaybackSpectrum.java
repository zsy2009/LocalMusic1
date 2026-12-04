package org.musiccloud.android;

import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Reads a small PCM window for the existing in-app equalizer. It never modifies the audio. */
@OptIn(markerClass = UnstableApi.class)
final class PlaybackSpectrum implements TeeAudioProcessor.AudioBufferSink {
    private static final int SIZE = 512;
    private final double[] real = new double[SIZE];
    private final double[] imaginary = new double[SIZE];
    private final double[] window = new double[SIZE];
    private volatile byte[] levels = new byte[0];
    private volatile boolean enabled;
    private int channels;
    private int encoding;
    private int stride;
    private int sampleRate;
    private int collected;
    private long lastFrame;

    PlaybackSpectrum() {
        for (int i = 0; i < SIZE; i++) window[i] = .5 - .5 * Math.cos(2 * Math.PI * i / (SIZE - 1));
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (!enabled) levels = new byte[0];
    }

    byte[] levels() { return levels; }

    @Override public void flush(int sampleRateHz, int channelCount, int audioEncoding) {
        stride = Math.max(1, sampleRateHz / 22050);
        sampleRate = sampleRateHz / stride;
        channels = channelCount;
        encoding = audioEncoding;
        collected = 0;
        lastFrame = 0;
        levels = new byte[0];
    }

    @Override public void handleBuffer(ByteBuffer buffer) {
        if (!enabled || encoding != C.ENCODING_PCM_16BIT || channels < 1 || sampleRate < 1) {
            collected = 0;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastFrame < 70) return;
        ByteBuffer pcm = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int frameBytes = channels * Short.BYTES;
        for (int index = pcm.position(); index + frameBytes <= pcm.limit(); index += frameBytes * stride) {
            int sample = 0;
            for (int channel = 0; channel < channels; channel++) sample += pcm.getShort(index + 2 * channel);
            real[collected] = (sample / (32768.0 * channels)) * window[collected];
            imaginary[collected++] = 0;
            if (collected == SIZE) {
                publish();
                collected = 0;
                lastFrame = now;
                return;
            }
        }
    }

    private void publish() {
        for (int i = 1, reversed = 0; i < SIZE; i++) {
            int bit = SIZE >> 1;
            while ((reversed & bit) != 0) {
                reversed ^= bit;
                bit >>= 1;
            }
            reversed ^= bit;
            if (i < reversed) {
                double sample = real[i];
                real[i] = real[reversed];
                real[reversed] = sample;
            }
        }
        for (int size = 2; size <= SIZE; size <<= 1) {
            double angle = -2 * Math.PI / size;
            int half = size / 2;
            for (int offset = 0; offset < half; offset++) {
                double cosine = Math.cos(angle * offset);
                double sine = Math.sin(angle * offset);
                for (int left = offset; left < SIZE; left += size) {
                    int right = left + half;
                    double r = real[right] * cosine - imaginary[right] * sine;
                    double im = real[right] * sine + imaginary[right] * cosine;
                    real[right] = real[left] - r;
                    imaginary[right] = imaginary[left] - im;
                    real[left] += r;
                    imaginary[left] += im;
                }
            }
        }
        int count = Math.min(SIZE / 2 - 1, Math.max(1, 10_000 * SIZE / sampleRate));
        byte[] result = new byte[count];
        for (int i = 0; i < count; i++) {
            double amplitude = 4 * Math.hypot(real[i + 1], imaginary[i + 1]) / SIZE;
            double decibels = 20 * Math.log10(Math.max(1e-5, amplitude));
            result[i] = (byte) Math.max(0, Math.min(255, (decibels + 90) * 3));
        }
        if (enabled) levels = result;
    }
}
