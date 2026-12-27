package com.mikudeck.beta;

import android.media.audiofx.Visualizer;

import java.util.Locale;

public class MikuAudioVisualizer {

    public interface Listener {
        void onSpectrumBands(String csvBands, boolean hasRealSignal, float kickEnergy, float vocalEnergy);
    }

    private static final int BAND_COUNT = 42;
    private final Listener listener;
    private Visualizer visualizer;
    private long lastEmitMs = 0L;

    public MikuAudioVisualizer(Listener listener) {
        this.listener = listener;
    }

    public synchronized void start() {
        if (visualizer != null) return;
        try {
            Visualizer v = new Visualizer(0);
            int[] range = Visualizer.getCaptureSizeRange();
            int size = 1024;
            if (range != null && range.length >= 2) {
                size = Math.max(range[0], Math.min(range[1], 1024));
            }
            v.setCaptureSize(size);
            try {
                v.setScalingMode(Visualizer.SCALING_MODE_AS_PLAYED);
            } catch (Exception ignored) {
            }
            int rate = Math.min(Visualizer.getMaxCaptureRate(), 20000);
            v.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer vis, byte[] waveform, int samplingRate) {
                }

                @Override
                public void onFftDataCapture(Visualizer vis, byte[] fft, int samplingRate) {
                    handleFft(fft, samplingRate);
                }
            }, rate, false, true);
            v.setEnabled(true);
            visualizer = v;
        } catch (Exception ignored) {
            stop();
        }
    }

    public synchronized void stop() {
        if (visualizer != null) {
            try {
                visualizer.setEnabled(false);
            } catch (Exception ignored) {
            }
            try {
                visualizer.release();
            } catch (Exception ignored) {
            }
            visualizer = null;
        }
    }

    private void handleFft(byte[] fft, int samplingRate) {
        if (listener == null || fft == null || fft.length < 4) return;
        long now = System.currentTimeMillis();
        if (now - lastEmitMs < 33L) return;
        lastEmitMs = now;

        int numBins = fft.length / 2;
        // Android Visualizer reports samplingRate in milliHertz (e.g. 48000000 mHz)
        double srHz = samplingRate > 1000000
                ? (samplingRate / 1000.0)
                : (samplingRate >= 8000 ? (double) samplingRate : 48000.0);
        double binHz = srHz / (double) fft.length;

        int maxBin = Math.max(2, (int) (numBins * 0.72));
        float[] bands = new float[BAND_COUNT];
        float peak = 0f;

        for (int b = 0; b < BAND_COUNT; b++) {
            double t0 = (double) b / BAND_COUNT;
            double t1 = (double) (b + 1) / BAND_COUNT;
            int start = Math.max(1, (int) Math.floor(Math.pow(maxBin, t0)));
            int end = Math.max(start + 1, Math.min(maxBin, (int) Math.ceil(Math.pow(maxBin, t1))));

            float sum = 0f;
            int count = 0;
            for (int k = start; k < end && (2 * k + 1) < fft.length; k++) {
                float re = fft[2 * k];
                float im = fft[2 * k + 1];
                float mag = (float) Math.hypot(re, im) / 128.0f;
                sum += mag;
                count++;
            }
            float val = count > 0 ? Math.min(1.0f, sum / count) : 0f;
            bands[b] = val;
            if (val > peak) peak = val;
        }

        // Strict frequency-domain separation:
        // Kick & Sub-Bass: 35 Hz .. 145 Hz (completely below female vocal fundamental ~220-800 Hz+)
        // Vocal & Midrange: 300 Hz .. 3200 Hz (used to reject vocal-only spikes)
        int kickStart = Math.max(1, (int) Math.floor(35.0 / binHz));
        int kickEnd = Math.max(kickStart + 1, Math.min(numBins - 1, (int) Math.ceil(145.0 / binHz)));
        float kickWeightedSum = 0f;
        float kickWeightTotal = 0f;
        float kickMax = 0f;
        for (int k = kickStart; k <= kickEnd && (2 * k + 1) < fft.length; k++) {
            double freq = k * binHz;
            float re = fft[2 * k];
            float im = fft[2 * k + 1];
            float mag = (float) Math.hypot(re, im) / 128.0f;
            float w = freq <= 105.0 ? 1.35f : 0.75f;
            kickWeightedSum += mag * w;
            kickWeightTotal += w;
            if (mag > kickMax) kickMax = mag;
        }
        float kickAvg = kickWeightTotal > 0f ? (kickWeightedSum / kickWeightTotal) : 0f;
        float kickEnergy = Math.min(1.0f, kickAvg * 0.65f + kickMax * 0.35f);

        int vocalStart = Math.max(kickEnd + 1, (int) Math.floor(300.0 / binHz));
        int vocalEnd = Math.max(vocalStart + 1, Math.min(numBins - 1, (int) Math.ceil(3200.0 / binHz)));
        float vocalSum = 0f;
        int vocalCount = 0;
        for (int k = vocalStart; k <= vocalEnd && (2 * k + 1) < fft.length; k++) {
            float re = fft[2 * k];
            float im = fft[2 * k + 1];
            float mag = (float) Math.hypot(re, im) / 128.0f;
            vocalSum += mag;
            vocalCount++;
        }
        float vocalEnergy = vocalCount > 0 ? Math.min(1.0f, vocalSum / vocalCount) : 0f;

        StringBuilder sb = new StringBuilder(BAND_COUNT * 6);
        for (int i = 0; i < BAND_COUNT; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.3f", bands[i]));
        }
        listener.onSpectrumBands(sb.toString(), peak > 0.003f, kickEnergy, vocalEnergy);
    }
}
