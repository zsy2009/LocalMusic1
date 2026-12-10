package org.musiccloud.android;

import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Samples PCM on Media3's audio thread without changing the buffer sent to the output. */
@OptIn(markerClass = UnstableApi.class)
final class PlaybackSpectrum implements TeeAudioProcessor.AudioBufferSink {
    static final int BAND_COUNT = 24;
    private static final int FFT_SIZE = 1024;
    private static final long FRAME_INTERVAL_MS = 55;
    private static final byte[] NO_LEVELS = new byte[0];

    private final double[] real = new double[FFT_SIZE];
    private final double[] imaginary = new double[FFT_SIZE];
    private final double[] window = new double[FFT_SIZE];
    private final double[] cosines = new double[FFT_SIZE / 2];
    private final double[] sines = new double[FFT_SIZE / 2];
    private final int[] reversed = new int[FFT_SIZE];
    private final int[] edges = new int[BAND_COUNT + 1];
    private final double[] decibels = new double[BAND_COUNT];
    private volatile int samplingState;
    private volatile Frame frame = new Frame(-1, NO_LEVELS);
    private int generation = -1;
    private int channels;
    private int encoding;
    private int stride;
    private int collected;
    private long lastFrame;
    private double recentPeak;

    PlaybackSpectrum() {
        int reverseShift = Integer.SIZE - Integer.numberOfTrailingZeros(FFT_SIZE);
        for (int index = 0; index < FFT_SIZE; index++) {
            reversed[index] = Integer.reverse(index) >>> reverseShift;
            window[index] = .5 - .5 * Math.cos(2 * Math.PI * index / (FFT_SIZE - 1));
        }
        for (int index = 0; index < cosines.length; index++) {
            double angle = -2 * Math.PI * index / FFT_SIZE;
            cosines[index] = Math.cos(angle);
            sines[index] = Math.sin(angle);
        }
    }

    void setEnabled(boolean enabled) {
        int state = samplingState;
        if (((state & 1) != 0) != enabled) samplingState = state + 1;
    }

    byte[] levels() {
        Frame current = frame;
        int state = samplingState;
        return (state & 1) != 0 && current.generation == state ? current.levels : NO_LEVELS;
    }

    @Override public void flush(int sampleRateHz, int channelCount, int audioEncoding) {
        stride = Math.max(1, Math.round(sampleRateHz / 24_000f));
        int rate = sampleRateHz / stride;
        channels = rate > 0 ? channelCount : 0;
        encoding = audioEncoding;
        resetWindow();
        frame = new Frame(-1, NO_LEVELS);
        if (rate <= 0) return;
        double range = Math.min(14_000, rate * .49) / 40;
        edges[0] = 1;
        for (int band = 1; band <= BAND_COUNT; band++) {
            double frequency = 40 * Math.pow(range, band / (double) BAND_COUNT);
            int bin = (int) Math.round(frequency * FFT_SIZE / rate);
            edges[band] = Math.min(FFT_SIZE / 2, Math.max(edges[band - 1] + 1, bin));
        }
    }

    @Override public void handleBuffer(ByteBuffer buffer) {
        int state = samplingState;
        if ((state & 1) == 0 || channels < 1) return;
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) return;
        if (generation != state) {
            generation = state;
            resetWindow();
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastFrame < FRAME_INTERVAL_MS) return;
        ByteBuffer pcm = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int sampleBytes = encoding == C.ENCODING_PCM_FLOAT ? Float.BYTES : Short.BYTES;
        int frameBytes = channels * sampleBytes;
        for (int index = pcm.position(); index + frameBytes <= pcm.limit(); index += frameBytes * stride) {
            double sample = 0;
            for (int channel = 0; channel < channels; channel++) {
                int offset = index + sampleBytes * channel;
                sample += sampleBytes == Float.BYTES ? pcm.getFloat(offset) : pcm.getShort(offset) / 32768d;
            }
            int slot = reversed[collected];
            real[slot] = sample * window[collected] / channels;
            imaginary[slot] = 0;
            collected++;
            if (collected == FFT_SIZE) {
                frame = new Frame(state, measure());
                collected = 0;
                lastFrame = now;
                return;
            }
        }
    }

    private void resetWindow() {
        collected = 0;
        lastFrame = -FRAME_INTERVAL_MS;
        recentPeak = -55;
    }

    private byte[] measure() {
        for (int size = 2; size <= FFT_SIZE; size <<= 1) {
            int half = size / 2;
            int angleStep = FFT_SIZE / size;
            for (int offset = 0; offset < half; offset++) {
                double cosine = cosines[offset * angleStep];
                double sine = sines[offset * angleStep];
                for (int left = offset; left < FFT_SIZE; left += size) {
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
        double peak = -100;
        double scale = 4d / FFT_SIZE;
        for (int band = 0; band < BAND_COUNT; band++) {
            double power = 0;
            for (int bin = edges[band]; bin < edges[band + 1]; bin++) {
                power = Math.max(power, real[bin] * real[bin] + imaginary[bin] * imaginary[bin]);
            }
            decibels[band] = 10 * Math.log10(Math.max(1e-10, power * scale * scale));
            peak = Math.max(peak, decibels[band]);
        }
        // A short peak hold adapts the scale across tracks while leaving room above loud peaks.
        recentPeak = Math.max(peak, recentPeak - 1.4);
        double ceiling = Math.max(-36, recentPeak + 6);
        double floor = Math.max(-79, ceiling - 54);
        byte[] values = new byte[BAND_COUNT];
        for (int band = 0; band < values.length; band++) {
            double level = Math.max(0, (decibels[band] - floor) / (ceiling - floor));
            values[band] = (byte) Math.round(235 * Math.min(1, Math.sqrt(level)));
        }
        return values;
    }

    private record Frame(int generation, byte[] levels) { }
}
