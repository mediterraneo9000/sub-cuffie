package com.alessandro.subcuffie;

/** Ring buffer delay for interleaved stereo shorts. */
final class DelayLine {
    private final short[] ring;
    private int w = 0;
    // 1.26: when the delay changes, crossfade from the old delay to the new one over FADE frames (~1.3 ms at 48 kHz),
    // so the automatic compensation (steps of a few ms) never clicks.
    private static final int FADE = 64;
    private int curDelay = -1;
    private int prevDelay = -1;
    private int fadePos = FADE;

    DelayLine(int capacitySamples) {
        ring = new short[capacitySamples];
    }

    void clear() {
        java.util.Arrays.fill(ring, (short) 0);
        w = 0;
        curDelay = -1;
        prevDelay = -1;
        fadePos = FADE;
    }

    private int read(int i, int delay) {
        int N = ring.length;
        int idx = (w + i - delay) % N;
        if (idx < 0) idx += N;
        return ring[idx];
    }

    /** out[0..n) = input delayed by delaySamples (must be even for stereo). */
    void process(short[] in, int inOff, short[] out, int n, int delaySamples) {
        int N = ring.length;
        if (delaySamples < 0) delaySamples = 0;
        if (delaySamples > N - n) delaySamples = (N - n) & ~1;
        for (int i = 0; i < n; i++) ring[(w + i) % N] = in[inOff + i];
        if (curDelay < 0) { curDelay = delaySamples; prevDelay = delaySamples; fadePos = FADE; }
        else if (delaySamples != curDelay) {
            // restart the fade from whatever is being heard now (the previous target if the fade had finished)
            prevDelay = fadePos >= FADE ? curDelay : prevDelay;
            if (fadePos < FADE) prevDelay = curDelay;   // mid-fade change is rare (steps every ~10 ms, fade ~1.3 ms)
            curDelay = delaySamples;
            fadePos = 0;
        }
        for (int i = 0; i < n; i += 2) {
            int nw0 = read(i, curDelay);
            int nw1 = i + 1 < n ? read(i + 1, curDelay) : 0;
            if (fadePos < FADE) {
                int od0 = read(i, prevDelay);
                int od1 = i + 1 < n ? read(i + 1, prevDelay) : 0;
                int a = fadePos + 1;                       // 1..FADE
                out[i] = (short) ((od0 * (FADE - a) + nw0 * a) / FADE);
                if (i + 1 < n) out[i + 1] = (short) ((od1 * (FADE - a) + nw1 * a) / FADE);
                fadePos++;
            } else {
                out[i] = (short) nw0;
                if (i + 1 < n) out[i + 1] = (short) nw1;
            }
        }
        w = (w + n) % N;
    }

    static int samplesFor(int ms, int rate) {
        return (int) ((long) ms * rate / 1000L) * 2;
    }
}
