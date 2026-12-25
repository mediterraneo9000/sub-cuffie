package com.alessandro.subcuffie;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTrack;

final class Audio {
    static final String[] USAGE_LABELS = {
            "Musica (consigliato)", "Gioco", "Assistente", "Accessibilità"};

    static int usage(int mode) {
        switch (mode) {
            case 1: return AudioAttributes.USAGE_GAME;
            case 2: return AudioAttributes.USAGE_ASSISTANT;
            case 3: return AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY;
            default: return AudioAttributes.USAGE_MEDIA;
        }
    }

    /** Stereo 16-bit stream track, never capturable by others (no feedback loop), routed to dev if not null. */
    static AudioTrack track(int rate, int usage, AudioDeviceInfo dev, int bufMul) {
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                        ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build();
        AudioFormat f = new AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) min = rate / 10 * 4;
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(aa)
                .setAudioFormat(f)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(min * bufMul)
                .build();
        if (dev != null) t.setPreferredDevice(dev);
        t.play();
        return t;
    }

    /** Low-latency stream track: large capacity, but the effective buffer starts at the minimum
     *  (setBufferSizeInFrames) and is grown by the caller only when underruns happen. */
    static AudioTrack lowLatencyTrack(int rate, int usage, AudioDeviceInfo dev) {
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                        ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build();
        AudioFormat f = new AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) min = rate / 50 * 4;
        int capacity = Math.max(min * 2, rate * 4 / 5); // up to ~200 ms if ever needed
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(aa)
                .setAudioFormat(f)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(capacity)
                .build();
        if (dev != null) t.setPreferredDevice(dev);
        t.setBufferSizeInFrames(min / 4);
        t.play();
        return t;
    }

    /** Native mixer rate (44.1/48 kHz) to avoid resampling; 48 kHz otherwise. */
    static int nativeRate(android.media.AudioManager am) {
        try {
            int r = Integer.parseInt(am.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
            if (r == 44100 || r == 48000) return r;
        } catch (Exception ignored) {}
        return 48000;
    }

    /** Hidden AudioTrack.getLatency() (ms, includes the output path); -1 if not accessible. */
    static int hiddenLatency(AudioTrack t) {
        try {
            java.lang.reflect.Method m = AudioTrack.class.getMethod("getLatency");
            Object o = m.invoke(t);
            return o instanceof Integer ? (Integer) o : -1;
        } catch (Throwable e) {
            return -1;
        }
    }

    /** Volume 0..1.5; above 1.0 a soft clipper keeps peaks from hard-clipping. */
    static void gain(short[] b, int n, float g) {
        if (g == 1f) return;
        boolean clip = g > 1f;
        for (int i = 0; i < n; i++) {
            float x = b[i] / 32768f * g;
            if (clip) {
                float a = Math.abs(x);
                if (a > 0.7f) {
                    float y = 0.7f + 0.3f * (float) Math.tanh((a - 0.7f) / 0.3f);
                    x = x < 0 ? -y : y;
                }
            }
            int v = Math.round(x * 32767f);
            if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
            b[i] = (short) v;
        }
    }

    static int peak(short[] b, int off, int n) {
        int p = 0;
        for (int i = off; i < off + n; i++) {
            int a = b[i] < 0 ? -b[i] : b[i];
            if (a > p) p = a;
        }
        return p;
    }

    private Audio() {}
}
