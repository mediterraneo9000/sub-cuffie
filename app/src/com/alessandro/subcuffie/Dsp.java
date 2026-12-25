package com.alessandro.subcuffie;

/** 16 kHz -> 48 kHz polyphase upsampler and Linkwitz-Riley 24 dB/oct low-pass for "modalità subwoofer". */
final class Dsp {
    /** x3 interpolator: 48-tap windowed-sinc FIR (cut-off 7.2 kHz at 48 kHz), split in 3 phases of 16 taps. */
    static final class Upsampler3 {
        private static final int TAPS = 48, PER = 16;
        private final float[][] ph = new float[3][PER];
        private final float[] hist = new float[PER * 2];
        private int pos = 0;

        Upsampler3() {
            double fc = 7200.0 / 48000.0;
            double[] h = new double[TAPS];
            double sum = 0;
            for (int n = 0; n < TAPS; n++) {
                double m = n - (TAPS - 1) / 2.0;
                double sinc = m == 0 ? 2 * fc : Math.sin(2 * Math.PI * fc * m) / (Math.PI * m);
                double w = 0.42 - 0.5 * Math.cos(2 * Math.PI * n / (TAPS - 1)) + 0.08 * Math.cos(4 * Math.PI * n / (TAPS - 1));
                h[n] = sinc * w;
                sum += h[n];
            }
            for (int n = 0; n < TAPS; n++) ph[n % 3][n / 3] = (float) (h[n] * 3.0 / sum);
        }

        /** in: n mono samples at 16 kHz -> out: interleaved stereo at 48 kHz (6n shorts). Returns 6n. */
        int process(short[] in, int n, short[] out) {
            int o = 0;
            for (int i = 0; i < n; i++) {
                pos = (pos + PER - 1) % PER;
                hist[pos] = in[i];
                hist[pos + PER] = in[i];
                for (int p = 0; p < 3; p++) {
                    float[] c = ph[p];
                    float acc = 0;
                    for (int k = 0; k < PER; k++) acc += c[k] * hist[pos + k];
                    int v = Math.round(acc);
                    if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
                    out[o++] = (short) v;
                    out[o++] = (short) v;
                }
            }
            return o;
        }
    }

    /** Linkwitz-Riley 4th order low-pass = two cascaded Butterworth (Q = 0.7071) biquads, on the mono sum. */
    static final class SubFilter {
        private float b0, b1, b2, a1, a2;
        private float z1a, z2a, z1b, z2b;
        private int curRate = -1, curHz = -1;

        void setup(int rate, int hz) {
            if (rate == curRate && hz == curHz) return;
            curRate = rate;
            curHz = hz;
            double w0 = 2 * Math.PI * hz / rate;
            double cos = Math.cos(w0), alpha = Math.sin(w0) / (2 * 0.70710678);
            double a0 = 1 + alpha;
            b0 = (float) ((1 - cos) / 2 / a0);
            b1 = (float) ((1 - cos) / a0);
            b2 = b0;
            a1 = (float) (-2 * cos / a0);
            a2 = (float) ((1 - alpha) / a0);
        }

        void reset() { z1a = z2a = z1b = z2b = 0; }

        private float stage1(float x) {
            float y = b0 * x + z1a;
            z1a = b1 * x - a1 * y + z2a;
            z2a = b2 * x - a2 * y;
            return y;
        }

        private float stage2(float x) {
            float y = b0 * x + z1b;
            z1b = b1 * x - a1 * y + z2b;
            z2b = b2 * x - a2 * y;
            return y;
        }

        /** In place on interleaved stereo: mono sum -> LR4 low-pass -> gain -> soft clip -> both channels. */
        void process(short[] b, int n, float gain) {
            for (int i = 0; i + 1 < n; i += 2) {
                float x = (b[i] + b[i + 1]) * 0.5f;
                float y = stage2(stage1(x)) * gain / 32768f;
                float a = Math.abs(y);
                if (a > 0.7f) {
                    float s = 0.7f + 0.3f * (float) Math.tanh((a - 0.7f) / 0.3f);
                    y = y < 0 ? -s : s;
                }
                int v = Math.round(y * 32767f);
                if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
                b[i] = (short) v;
                b[i + 1] = (short) v;
            }
        }
    }

    /** 1.55: 2nd-order Butterworth stereo high-pass filter (12 dB/oct) for carTr only in BT HQ (st=7). */
    static final class CarHighPass {
        private float b0, b1, b2, a1, a2;
        private float z1L, z2L, z1R, z2R;
        private int curRate = -1, curHz = -1;

        void setup(int rate, int hz) {
            if (rate == curRate && hz == curHz) return;
            curRate = rate;
            curHz = hz;
            double w0 = 2.0 * Math.PI * hz / rate;
            double cos = Math.cos(w0), alpha = Math.sin(w0) / (2.0 * 0.70710678);
            double a0 = 1.0 + alpha;
            b0 = (float) (((1.0 + cos) * 0.5) / a0);
            b1 = (float) (-(1.0 + cos) / a0);
            b2 = b0;
            a1 = (float) ((-2.0 * cos) / a0);
            a2 = (float) ((1.0 - alpha) / a0);
        }

        void reset() { z1L = z2L = z1R = z2R = 0f; }

        /** In place on interleaved stereo PCM. */
        void process(short[] b, int n) {
            for (int i = 0; i + 1 < n; i += 2) {
                float xL = b[i];
                float yL = b0 * xL + z1L;
                z1L = b1 * xL - a1 * yL + z2L;
                z2L = b2 * xL - a2 * yL;
                int vL = Math.round(yL);
                if (vL > 32767) vL = 32767; else if (vL < -32768) vL = -32768;
                b[i] = (short) vL;

                float xR = b[i + 1];
                float yR = b0 * xR + z1R;
                z1R = b1 * xR - a1 * yR + z2R;
                z2R = b2 * xR - a2 * yR;
                int vR = Math.round(yR);
                if (vR > 32767) vR = 32767; else if (vR < -32768) vR = -32768;
                b[i + 1] = (short) vR;
            }
        }
    }

    private Dsp() {}
}
