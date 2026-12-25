package com.alessandro.subcuffie;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;

import java.util.Arrays;
import java.util.Locale;

/**
 * 1.27: Acoustic auto-calibration ("tic tac").
 * Plays 3 short 60-150 Hz logarithmic chirps to the car (Bluetooth) and 3 to the sub (USB-C / jack / Wi-Fi),
 * captures them continuously through the phone's built-in microphone (UNPROCESSED/MIC, never HFP),
 * detects arrival times with a polarity-invariant quadrature matched-filter envelope, and computes the exact
 * Live.delayMs needed so both outputs arrive in sync.
 */
final class AutoCalib {
    // 1.28: 70-145 Hz, inside the JBL BassPro Lite 50-150 Hz low-pass, stronger level (0.85)
    static final double F0_HZ = 70.0;
    static final double F1_HZ = 145.0;
    // 1.53: distinct higher-frequency chirp for the car speakers (600-1200 Hz) so car and sub are unmistakable
    static final double CAR_F0_HZ = 600.0;
    static final double CAR_F1_HZ = 1200.0;
    // 1.53: continuous -45 dBFS pilot tone on outSub (3 kHz, outside both 70-145 Hz and 600-1200 Hz bands)
    // so USB-C DAC/speakers never see exact digital zeros and never drop into auto-standby.
    static final double PILOT_HZ = 3000.0;
    static final double PILOT_AMP = 0.00562341325;   // -45 dBFS (~184 PCM counts)
    // 1.29: 120 ms Tukey window (15% cosine taper each side) at 0.98: ~+8.8 dB energy vs 1.28
    static final int CHIRP_MS = 120;
    static final double CHIRP_AMP = 0.98;
    static final double TUKEY_ALPHA = 0.30;
    static final int PULSES = 3;

    static final int LEAD_SILENCE_MS = 600;
    static final int GAP_WIRED_MS = 1200;   // 1.29: > 1000 ms search + 120 ms chirp, no overlap
    static final int TAIL_WIRED_MS = 1050;
    static final int SEARCH_WIRED_MIN_MS = 0;
    static final int SEARCH_WIRED_MAX_MS = 1000;

    static final int GAP_WIFI_SUB_MS = 1200;
    static final int TAIL_WIFI_MS = 6200;
    static final int SEARCH_WIFI_SUB_MIN_MS = 4000;
    static final int SEARCH_WIFI_SUB_MAX_MS = 6200;

    static final double WIRED_DAC_EST_MS = 15.0;   // 1.32: wired DAC + cable delay beyond the AudioTrack buffer
    static final double MIN_SNR = 4.0;
    static final int MIN_PEAK_ABS = 12;     // 1.29: UNPROCESSED mic is unamplified (sub peaks are tiny)
    static final double MAX_SPREAD_MS = 25.0;

    private static volatile boolean requested = false;
    private static volatile boolean cancelRequested = false;

    static void requestStart() {
        cancelRequested = false;
        requested = true;
        Live.calibRunning = true;
        Live.calibOk = 0;
        Live.calibStatus = "Avvio autocalibrazione…";
    }

    static void requestCancel() {
        requested = false;
        cancelRequested = true;
    }

    static boolean consumeRequest() {
        if (!requested) return false;
        requested = false;
        return true;
    }

    static boolean isCancelRequested() {
        return cancelRequested;
    }

    static void fail(String msg) {
        requested = false;
        cancelRequested = false;
        Live.calibRunning = false;
        Live.calibOk = -1;
        Live.calibStatus = msg;
        DebugLogger.event("CALIB_DONE", "errore: " + msg);   // 1.34
    }

    // ---------- Pure DSP / math (JVM unit-testable) ----------

    /** 1.29: Tukey window, cosine taper over TUKEY_ALPHA/2 at each end, flat 1.0 in the middle. */
    static double tukey(int n, int L) {
        double x = (double) n / (L - 1);
        double a = TUKEY_ALPHA;
        if (x < a / 2) return 0.5 * (1.0 + Math.cos(Math.PI * (2.0 * x / a - 1.0)));
        if (x > 1.0 - a / 2) return 0.5 * (1.0 + Math.cos(Math.PI * (2.0 * x / a - 2.0 / a + 1.0)));
        return 1.0;
    }

    /** Generates a Tukey-windowed logarithmic sine chirp from f0Hz to f1Hz. */
    static short[] makeChirpMono(int rate) {
        return makeChirpMono(rate, F0_HZ, F1_HZ);
    }

    static short[] makeChirpMono(int rate, double f0Hz, double f1Hz) {
        int L = Math.max(64, rate * CHIRP_MS / 1000);
        short[] out = new short[L];
        double T = (double) L / rate;
        double ratio = f1Hz / f0Hz;
        double lnRatio = Math.log(ratio);
        for (int n = 0; n < L; n++) {
            double t = (double) n / rate;
            double w = tukey(n, L);
            double phase = 2.0 * Math.PI * f0Hz * T * (Math.pow(ratio, t / T) - 1.0) / lnRatio;
            out[n] = (short) Math.round(32767.0 * CHIRP_AMP * w * Math.sin(phase));
        }
        return out;
    }

    /** Returns unit-energy quadrature matched-filter templates { rSin, rCos } of length L. */
    static double[][] makeQuadTemplates(int rate) {
        return makeQuadTemplates(rate, F0_HZ, F1_HZ);
    }

    static double[][] makeQuadTemplates(int rate, double f0Hz, double f1Hz) {
        int L = Math.max(64, rate * CHIRP_MS / 1000);
        double[] rSin = new double[L];
        double[] rCos = new double[L];
        double T = (double) L / rate;
        double ratio = f1Hz / f0Hz;
        double lnRatio = Math.log(ratio);
        double eSin = 0.0, eCos = 0.0;
        for (int n = 0; n < L; n++) {
            double t = (double) n / rate;
            double w = tukey(n, L);
            double phase = 2.0 * Math.PI * f0Hz * T * (Math.pow(ratio, t / T) - 1.0) / lnRatio;
            double s = w * Math.sin(phase);
            double c = w * Math.cos(phase);
            rSin[n] = s;
            rCos[n] = c;
            eSin += s * s;
            eCos += c * c;
        }
        double invS = eSin > 0 ? 1.0 / Math.sqrt(eSin) : 1.0;
        double invC = eCos > 0 ? 1.0 / Math.sqrt(eCos) : 1.0;
        for (int n = 0; n < L; n++) {
            rSin[n] *= invS;
            rCos[n] *= invC;
        }
        return new double[][]{ rSin, rCos };
    }

    static final class PeakResult {
        final int sampleIndex;
        final double peakEnv;
        final double snr;
        final int peakAbs;
        final boolean valid;

        PeakResult(int sampleIndex, double peakEnv, double snr, int peakAbs, boolean valid) {
            this.sampleIndex = sampleIndex;
            this.peakEnv = peakEnv;
            this.snr = snr;
            this.peakAbs = peakAbs;
            this.valid = valid;
        }
    }

    /**
     * Two-stage coarse-to-fine quadrature matched-filter peak detector.
     * Coarse stage decimates by D (~2 kHz, >10x above 150 Hz chirp) for <2 ms runtime;
     * fine stage refines +/-2*D samples at full sample rate for single-sample (0.02 ms) precision.
     * Completely invariant to speaker polarity (0° / 180° phase inversion).
     */
    static PeakResult detectPeak(short[] mic, int micLen, int searchStart, int searchEnd, int rate,
                                 double[] rSin, double[] rCos) {
        return detectPeak(mic, micLen, searchStart, searchEnd, rate, rSin, rCos, F1_HZ);
    }

    static PeakResult detectPeak(short[] mic, int micLen, int searchStart, int searchEnd, int rate,
                                 double[] rSin, double[] rCos, double f1Hz) {
        int L = rSin.length;
        int start = Math.max(0, searchStart);
        int end = Math.min(micLen - L, searchEnd);
        if (end <= start) return new PeakResult(-1, 0, 0, 0, false);

        // Coarse sample rate >= 5 * f1Hz (min 2 kHz): 2 kHz for 70-145 Hz sub, 6 kHz (D=8 at 48 kHz) for 600-1200 Hz car
        int coarseHz = Math.max(2000, (int) Math.ceil(f1Hz * 5.0));
        int D = Math.max(1, rate / coarseHz);
        int Lc = L / D;
        double[] cSin = new double[Lc];
        double[] cCos = new double[Lc];
        double ecS = 0, ecC = 0;
        for (int k = 0; k < Lc; k++) {
            double ss = 0, cc = 0;
            int base = k * D;
            for (int j = 0; j < D; j++) {
                ss += rSin[base + j];
                cc += rCos[base + j];
            }
            cSin[k] = ss;
            cCos[k] = cc;
            ecS += ss * ss;
            ecC += cc * cc;
        }
        double invS = ecS > 0 ? 1.0 / Math.sqrt(ecS) : 1.0;
        double invC = ecC > 0 ? 1.0 / Math.sqrt(ecC) : 1.0;
        for (int k = 0; k < Lc; k++) {
            cSin[k] *= invS;
            cCos[k] *= invC;
        }

        int winLen = (end - start) + L;
        int Mc = winLen / D;
        int numLagC = Mc - Lc + 1;
        if (numLagC <= 0) return new PeakResult(-1, 0, 0, 0, false);

        double[] cMic = new double[Mc];
        for (int k = 0; k < Mc; k++) {
            double sum = 0;
            int base = start + k * D;
            for (int j = 0; j < D; j++) sum += mic[base + j];
            cMic[k] = sum / D;
        }

        double[] envC = new double[numLagC];
        int bestMc = 0;
        double bestEnvC = -1.0;
        for (int m = 0; m < numLagC; m++) {
            double ds = 0, dc = 0;
            for (int k = 0; k < Lc; k++) {
                double v = cMic[m + k];
                ds += v * cSin[k];
                dc += v * cCos[k];
            }
            double e = Math.hypot(ds, dc);
            envC[m] = e;
            if (e > bestEnvC) {
                bestEnvC = e;
                bestMc = m;
            }
        }

        // Noise RMS outside [bestMc - Lc, bestMc + Lc]
        double noiseSq = 0;
        int noiseN = 0;
        for (int m = 0; m < numLagC; m++) {
            if (Math.abs(m - bestMc) > Lc) {
                noiseSq += envC[m] * envC[m];
                noiseN++;
            }
        }
        double noiseRms = noiseN > 0 ? Math.sqrt(noiseSq / noiseN) : 0.0;
        double snr = noiseRms > 1e-9 ? bestEnvC / noiseRms : (bestEnvC > 100.0 ? 99.0 : 0.0);

        // Fine search at full sample rate around coarse peak
        int coarsePos = start + bestMc * D;
        int fStart = Math.max(start, coarsePos - 2 * D);
        int fEnd = Math.min(end, coarsePos + 2 * D);
        int bestM = coarsePos;
        double bestEnv = -1.0;
        for (int m = fStart; m <= fEnd; m++) {
            double ds = 0, dc = 0;
            for (int n = 0; n < L; n++) {
                double v = mic[m + n];
                ds += v * rSin[n];
                dc += v * rCos[n];
            }
            double e = Math.hypot(ds, dc);
            if (e > bestEnv) {
                bestEnv = e;
                bestM = m;
            }
        }

        int peakAbs = 0;
        for (int n = 0; n < L && bestM + n < micLen; n++) {
            int a = Math.abs((int) mic[bestM + n]);
            if (a > peakAbs) peakAbs = a;
        }
        boolean ok = snr >= MIN_SNR && peakAbs >= MIN_PEAK_ABS;
        return new PeakResult(bestM, bestEnv, snr, peakAbs, ok);
    }

    static final class ChannelResult {
        final boolean ok;
        final double latencyMs;
        final int validCount;
        final double minSnr;
        final double spreadMs;

        String pulses = "";   // 1.29: per-pulse summary for the Debug log

        ChannelResult(boolean ok, double latencyMs, int validCount, double minSnr, double spreadMs) {
            this.ok = ok;
            this.latencyMs = latencyMs;
            this.validCount = validCount;
            this.minSnr = minSnr;
            this.spreadMs = spreadMs;
        }
    }

    /** Analyzes 3 pulses for one channel (car or sub), returning median latency and validity. */
    static ChannelResult analyzeChannel(short[] mic, int micLen, long micStartNs, long[] sendNs,
                                        int searchMinMs, int searchMaxMs, int rate) {
        return analyzeChannel(mic, micLen, micStartNs, sendNs, searchMinMs, searchMaxMs, rate, F0_HZ, F1_HZ);
    }

    static ChannelResult analyzeChannel(short[] mic, int micLen, long micStartNs, long[] sendNs,
                                        int searchMinMs, int searchMaxMs, int rate, double f0Hz, double f1Hz) {
        double[][] tmpl = makeQuadTemplates(rate, f0Hz, f1Hz);
        double[] rSin = tmpl[0], rCos = tmpl[1];
        double[] lats = new double[sendNs.length];
        int valid = 0;
        double minSnr = 999.0;
        StringBuilder pulses = new StringBuilder();

        for (int i = 0; i < sendNs.length; i++) {
            double sendOffsetSamples = (sendNs[i] - micStartNs) * (double) rate / 1_000_000_000.0;
            int sStart = (int) Math.floor(sendOffsetSamples + searchMinMs * (double) rate / 1000.0);
            int sEnd = (int) Math.ceil(sendOffsetSamples + searchMaxMs * (double) rate / 1000.0);
            PeakResult pr = detectPeak(mic, micLen, sStart, sEnd, rate, rSin, rCos, f1Hz);
            double pLat = (pr.sampleIndex - sendOffsetSamples) * 1000.0 / rate;
            if (i > 0) pulses.append(", ");
            pulses.append(String.format(Locale.ITALY, "%d:%s %.0fms snr %.1f pk %d", i + 1,
                    pr.valid ? "ok" : "no", pLat, pr.snr, pr.peakAbs));
            if (pr.valid) {
                double latMs = (pr.sampleIndex - sendOffsetSamples) * 1000.0 / rate;
                lats[valid++] = latMs;
                if (pr.snr < minSnr) minSnr = pr.snr;
            }
        }
        if (valid < 2) {
            { ChannelResult cr = new ChannelResult(false, 0, valid, valid == 0 ? 0 : minSnr, 999.0); cr.pulses = pulses.toString(); return cr; }
        }
        Arrays.sort(lats, 0, valid);
        if (valid == 3) {
            double d01 = lats[1] - lats[0];
            double d12 = lats[2] - lats[1];
            if (lats[2] - lats[0] <= MAX_SPREAD_MS * 1.2) {
                { ChannelResult cr = new ChannelResult(true, lats[1], 3, minSnr, lats[2] - lats[0]); cr.pulses = pulses.toString(); return cr; }
            }
            if (d01 <= MAX_SPREAD_MS && d01 <= d12) {
                { ChannelResult cr = new ChannelResult(true, 0.5 * (lats[0] + lats[1]), 2, minSnr, d01); cr.pulses = pulses.toString(); return cr; }
            }
            if (d12 <= MAX_SPREAD_MS) {
                { ChannelResult cr = new ChannelResult(true, 0.5 * (lats[1] + lats[2]), 2, minSnr, d12); cr.pulses = pulses.toString(); return cr; }
            }
            { ChannelResult cr = new ChannelResult(false, lats[1], 3, minSnr, Math.min(d01, d12)); cr.pulses = pulses.toString(); return cr; }
        }
        // valid == 2
        double spread = lats[1] - lats[0];
        if (spread <= MAX_SPREAD_MS) {
            { ChannelResult cr = new ChannelResult(true, 0.5 * (lats[0] + lats[1]), 2, minSnr, spread); cr.pulses = pulses.toString(); return cr; }
        }
        { ChannelResult cr = new ChannelResult(false, 0.5 * (lats[0] + lats[1]), 2, minSnr, spread); cr.pulses = pulses.toString(); return cr; }
    }

    /**
     * Computes Live.delayMs so that T_car + carDelay == T_sub + subDelay,
     * matching the exact active branch in SubService.java.
     */
    static int computeDelayMs(double tCarMs, double tSubMs, boolean wifiMode, boolean hqMode, int kMs) {
        long diff = Math.round(tCarMs - tSubMs);
        long d;
        if (wifiMode && hqMode) {
            d = diff + 5000L;
        } else if (hqMode) {
            d = diff - kMs - 1000L;
        } else {
            d = diff - 1000L;
        }
        return (int) Math.max(-2000L, Math.min(2000L, d));
    }

    // ---------- Continuous microphone recorder (UNPROCESSED / MIC only) ----------

    private static final class MicRecorder {
        private final int rate;
        private final Context ctx;
        volatile String routedInfo = "microfono: n/d";
        volatile boolean routedBuiltin = false;
        private final short[] buf;
        private final long[] estStarts;
        private int estCount = 0;
        private volatile int len = 0;
        private volatile boolean stop = false;
        private volatile String error = null;
        private Thread thread;
        private AudioRecord rec;

        MicRecorder(Context ctx, int rate, int maxSec) {
            this.ctx = ctx;
            this.rate = rate;
            this.buf = new short[rate * maxSec];
            this.estStarts = new long[maxSec * 120];
        }

        boolean start() {
            int minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                error = "Microfono non supportato a " + rate + " Hz";
                return false;
            }
            int bufBytes = Math.max(minBuf * 2, rate / 5 * 2);
            // 1.31: in 1.30 the first attempt (CAMCORDER on USB-Audio) was kept OPEN in a fallback while the next
            // sources were tried, so every later AudioRecord was pinned to the same USB-Audio input. Now a candidate
            // that does not reach the built-in mic is stopped and released BEFORE the next one is created.
            AudioDeviceInfo builtin = findBuiltinMic();
            AudioRecord ar = null;
            String srcName = "";
            int lastSrc = -1;
            boolean lastPref = false;
            StringBuilder tries = new StringBuilder();
            // NEVER use VOICE_COMMUNICATION or VOICE_RECOGNITION: those switch Bluetooth out of A2DP to HFP!
            // 1.54: try UNPROCESSED first (same as AutoVol, which keeps USB-C audible on MIUI while recording)
            int[] sources = { MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.CAMCORDER };
            String[] names = { "UNPROCESSED+pref", "MIC+pref", "CAMCORDER+pref" };
            for (int si = 0; si < sources.length && ar == null; si++) {
                AudioRecord cand = null;
                boolean keep = false;
                try {
                    cand = new AudioRecord(sources[si], rate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                    if (cand.getState() != AudioRecord.STATE_INITIALIZED) {
                        tries.append(names[si]).append(": init fallito; ");
                        continue;
                    }
                    boolean pref = false;
                    if (builtin != null) { try { pref = cand.setPreferredDevice(builtin); } catch (Throwable ignored) {} }
                    cand.startRecording();
                    if (cand.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        tries.append(names[si]).append(": avvio fallito; ");
                        continue;
                    }
                    AudioDeviceInfo rd = waitRouted(cand);
                    boolean isBuiltin = rd != null && rd.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC;
                    tries.append(names[si]).append(builtin == null ? " (mic interno non trovato)" : pref ? " (pref ok)" : " (pref no)")
                            .append(" -> ").append(describeDev(rd)).append("; ");
                    if (isBuiltin || builtin == null) {
                        ar = cand; srcName = names[si]; keep = true;
                    } else {
                        lastSrc = sources[si]; lastPref = pref;
                    }
                } catch (Throwable t) {
                    tries.append(names[si]).append(": ").append(t.getClass().getSimpleName()).append("; ");
                } finally {
                    if (!keep && cand != null) {
                        try { cand.stop(); } catch (Exception ignored) {}
                        try { cand.release(); } catch (Exception ignored) {}
                    }
                }
            }
            if (ar == null && lastSrc >= 0) {
                // No attempt reached the built-in mic: record on the external input anyway so the diagnostics show
                // its level, but say clearly that the phone kept the USB-C mic.
                AudioRecord cand = null;
                try {
                    cand = new AudioRecord(lastSrc, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                    if (cand.getState() == AudioRecord.STATE_INITIALIZED) {
                        if (builtin != null) { try { cand.setPreferredDevice(builtin); } catch (Throwable ignored) {} }
                        cand.startRecording();
                        ar = cand; srcName = "ripiego su ingresso esterno";
                        tries.append("nessun tentativo sul mic interno: riaperto un solo ingresso di ripiego -> ")
                                .append(describeDev(waitRouted(cand))).append("; ");
                    } else { cand.release(); }
                } catch (Throwable t) {
                    if (cand != null) try { cand.release(); } catch (Exception ignored) {}
                }
            }
            if (ar == null) {
                error = "Impossibile aprire il microfono (controlla il permesso)";
                Live.calibLog = "microfono: apertura fallita [" + tries.toString().trim() + "]";
                return false;
            }
            rec = ar;
            AudioDeviceInfo rd = rec.getRoutedDevice();
            routedBuiltin = rd != null && rd.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC;
            routedInfo = "microfono: sorgente " + srcName + ", ingresso " + describeDev(rd)
                    + (builtin == null ? ", mic interno non trovato" : "")
                    + " [" + tries.toString().trim() + "]";
            thread = new Thread(() -> {
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
                int block = Math.max(128, rate / 100);   // 10 ms blocks
                int blocksRead = 0;
                while (!stop && len < buf.length) {
                    int want = Math.min(block, buf.length - len);
                    int r = rec.read(buf, len, want);
                    if (r < 0) {
                        error = "Errore lettura microfono (" + r + ")";
                        break;
                    }
                    if (r == 0) continue;
                    long tEnd = System.nanoTime();
                    len += r;
                    blocksRead++;
                    if (blocksRead > 2 && estCount < estStarts.length) {
                        estStarts[estCount++] = tEnd - ((long) len * 1_000_000_000L) / rate;
                    }
                }
            }, "sub-calib-mic");
            thread.start();
            return true;
        }

        void stopAndJoin() {
            stop = true;
            if (rec != null) {
                try { rec.stop(); } catch (Exception ignored) {}
            }
            if (thread != null) {
                try { thread.join(600); } catch (InterruptedException ignored) {}
            }
            if (rec != null) {
                try { rec.release(); } catch (Exception ignored) {}
                rec = null;
            }
        }

        /** 1.28: routed device can be null right after startRecording; poll briefly. */
        private static AudioDeviceInfo waitRouted(AudioRecord a) {
            AudioDeviceInfo rd = null;
            for (int i = 0; i < 10 && rd == null; i++) {
                try { rd = a.getRoutedDevice(); } catch (Throwable ignored) {}
                if (rd == null) try { Thread.sleep(15); } catch (InterruptedException ignored) {}
            }
            return rd;
        }

        void refreshRouted() {
            try {
                if (rec != null) {
                    AudioDeviceInfo rd = rec.getRoutedDevice();
                    if (rd != null) {
                        routedBuiltin = rd.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC;
                        routedInfo = routedInfo + ", a fine registrazione: " + describeDev(rd);
                    }
                }
            } catch (Throwable ignored) {}
        }

        /** Built-in microphone input; prefers the primary (bottom/main) mic when several are listed. */
        private AudioDeviceInfo findBuiltinMic() {
            if (ctx == null) return null;
            try {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return null;
                AudioDeviceInfo best = null;
                for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                    if (d.getType() != AudioDeviceInfo.TYPE_BUILTIN_MIC) continue;
                    if (best == null || micScore(d) > micScore(best)) best = d;
                }
                return best;
            } catch (Throwable t) {
                return null;
            }
        }

        private static int micScore(AudioDeviceInfo d) {
            String a = "";
            try { if (d.getAddress() != null) a = d.getAddress().toLowerCase(Locale.ROOT); } catch (Throwable ignored) {}
            if (a.contains("bottom") || a.contains("primary") || a.contains("main")) return 2;
            if (a.contains("back") || a.contains("top") || a.contains("secondary")) return 0;
            return 1;
        }

        long computeMicStartNs() {
            if (estCount == 0) return System.nanoTime() - ((long) len * 1_000_000_000L) / rate;
            long[] copy = Arrays.copyOf(estStarts, estCount);
            Arrays.sort(copy);
            return copy[estCount / 2];
        }
    }

    // ---------- Active calibration session hooked into SubService ----------

    static String describeDev(AudioDeviceInfo d) {
        if (d == null) return "sconosciuto";
        String t;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: t = "mic interno"; break;
            case AudioDeviceInfo.TYPE_USB_HEADSET: t = "USB-C (cuffie/adattatore)"; break;
            case AudioDeviceInfo.TYPE_USB_DEVICE: t = "USB"; break;
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: t = "USB accessorio"; break;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: t = "jack con microfono"; break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: t = "Bluetooth SCO"; break;
            case AudioDeviceInfo.TYPE_TELEPHONY: t = "telefonia"; break;
            default: t = "tipo " + d.getType(); break;
        }
        String pn = "";
        try { if (d.getProductName() != null) pn = d.getProductName().toString(); } catch (Throwable ignored) {}
        String ad = "";
        try { if (d.getAddress() != null) ad = d.getAddress(); } catch (Throwable ignored) {}
        return t + (pn.isEmpty() ? "" : " «" + pn + "»") + (ad.isEmpty() ? "" : " [" + ad + "]");
    }

    interface Callback {
        void onSuccess(int newDelayMs, double tCarMs, double tSubMs);
    }

    static final class Session {
        private final int rate;
        private final boolean wifiMode;
        private final boolean hqMode;
        private final int kMs;
        private final short[] carChirp;
        private final short[] subChirp;
        private final MicRecorder mic;

        private final long[] carSendNs = new long[PULSES];
        private final long[] subSendNs = new long[PULSES];
        private final int[] pulseStartFrames = new int[PULSES * 2];
        private final int totalFrames;

        private int frameCursor = 0;
        private int lastPulseIdx = -1;
        volatile int wiredSubOutMs = -1;       // 1.32: normal subTr output buffer before calibration (wired)
        volatile int calSubOutMs = -1;         // 1.32: output buffer of the temporary MEDIA sub track
        volatile boolean tempMediaUsed = false;
        volatile boolean subFallbackUsed = false;
        void setWiredBuffers(int normalSubOutMs, int calOutMs, boolean temp) {
            wiredSubOutMs = normalSubOutMs; calSubOutMs = calOutMs; tempMediaUsed = temp;
        }
        volatile String subRouteLog = "n/d";   // 1.30: subTr routing seen during the sub pulses
        volatile String carRouteLog = "n/d";
        volatile String subRouteStart = "n/d"; // routing right after the mic started
        volatile String carRouteStart = "n/d";
        final StringBuilder subRouteSeen = new StringBuilder();
        final StringBuilder carRouteSeen = new StringBuilder();
        volatile int subPeakWritten = 0;       // 1.54: max |sample| actually written to subTr
        volatile int carPeakWritten = 0;       // 1.54: max |sample| actually written to carTr
        private boolean done = false;

        private Session(int rate, boolean wifiMode, boolean hqMode, int kMs, MicRecorder mic) {
            this.rate = rate;
            this.wifiMode = wifiMode;
            this.hqMode = hqMode;
            this.kMs = kMs;
            this.carChirp = makeChirpMono(rate, CAR_F0_HZ, CAR_F1_HZ);
            this.subChirp = makeChirpMono(rate, F0_HZ, F1_HZ);
            this.mic = mic;

            int leadF = rate * LEAD_SILENCE_MS / 1000;
            int gapCarF = rate * GAP_WIRED_MS / 1000;
            int gapSubF = rate * (wifiMode ? GAP_WIFI_SUB_MS : GAP_WIRED_MS) / 1000;
            int tailF = rate * (wifiMode ? TAIL_WIFI_MS : TAIL_WIRED_MS) / 1000;

            int cur = leadF;
            for (int i = 0; i < PULSES; i++) {
                pulseStartFrames[i] = cur;
                cur += gapCarF;
            }
            for (int i = 0; i < PULSES; i++) {
                pulseStartFrames[PULSES + i] = cur;
                cur += gapSubF;
            }
            this.totalFrames = cur - gapSubF + subChirp.length + tailF;
        }

        static Session start(Context ctx, int rate, boolean wifiMode, boolean hqMode, int kMs) {
            int maxSec = wifiMode ? 18 : 11;
            MicRecorder m = new MicRecorder(ctx, rate, maxSec);
            if (!m.start()) {
                fail(m.error != null ? m.error : "Errore avvio microfono");
                return null;
            }
            Live.calibRunning = true;
            Live.calibOk = 0;
            Live.calibStatus = "Silenzio iniziale…";
            DebugLogger.event("CALIB_START", "rate=" + rate + " wifi=" + wifiMode + " hq=" + hqMode);   // 1.34
            return new Session(rate, wifiMode, hqMode, kMs, m);
        }

        /**
         * Fills interleaved stereo outCar[0..len) and outSub[0..len) for the next audio chunk.
         * Call right before writing outCar/outSub to the AudioTracks.
         */
        void fillChunk(short[] outCar, short[] outSub, int len) {
            Arrays.fill(outCar, 0, len, (short) 0);
            int frames = len / 2;
            // 1.53: continuous -45 dBFS 3 kHz pilot on outSub (keeps USB-C DAC/speaker awake during car pings & gaps)
            double pilotStep = 2.0 * Math.PI * PILOT_HZ / rate;
            double pilotScale = 32767.0 * PILOT_AMP;
            for (int f = 0; f < frames; f++) {
                short ps = (short) Math.round(pilotScale * Math.sin(pilotStep * (frameCursor + f)));
                int idx = f * 2;
                outSub[idx] = ps;
                outSub[idx + 1] = ps;
            }
            long nowNs = System.nanoTime();
            int chunkEnd = frameCursor + frames;

            for (int p = 0; p < PULSES * 2; p++) {
                boolean isCar = p < PULSES;
                short[] srcChirp = isCar ? carChirp : subChirp;
                int pStart = pulseStartFrames[p];
                int pEnd = pStart + srcChirp.length;
                if (pEnd <= frameCursor || pStart >= chunkEnd) continue;

                short[] dst = isCar ? outCar : outSub;
                int f0 = Math.max(frameCursor, pStart);
                int f1 = Math.min(chunkEnd, pEnd);

                if (p > lastPulseIdx && pStart >= frameCursor && pStart < chunkEnd) {
                    lastPulseIdx = p;
                    long exactNs = nowNs + ((long) (pStart - frameCursor) * 1_000_000_000L) / rate;
                    if (isCar) {
                        carSendNs[p] = exactNs;
                        Live.calibStatus = "Calibro auto (" + (p + 1) + "/" + PULSES + ")…";
                    } else {
                        subSendNs[p - PULSES] = exactNs;
                        Live.calibStatus = "Calibro sub (" + (p - PULSES + 1) + "/" + PULSES + ")…";
                    }
                }
                for (int f = f0; f < f1; f++) {
                    int s = srcChirp[f - pStart];
                    int idx = (f - frameCursor) * 2;
                    int l = dst[idx] + s;
                    int r = dst[idx + 1] + s;
                    dst[idx] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, l));
                    dst[idx + 1] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, r));
                }
            }

            frameCursor = chunkEnd;
            if (frameCursor >= totalFrames) {
                done = true;
            }
        }

        boolean isDone() {
            return done;
        }

        /** 1.30: called by SubService while calibration runs; records where sub/car tracks are routed. */
        void notePeaks(int carPk, int subPk) {
            if (carPk > carPeakWritten) carPeakWritten = carPk;
            if (subPk > subPeakWritten) subPeakWritten = subPk;
        }

        void noteRoutes(String sub, String car, boolean atStart) {
            if (atStart) { subRouteStart = sub; carRouteStart = car; }
            if (lastPulseIdx >= PULSES) addSeen(subRouteSeen, sub);
            else if (lastPulseIdx >= 0) addSeen(carRouteSeen, car);
        }

        private static void addSeen(StringBuilder sb, String s) {
            if (s == null) return;
            String cur = sb.toString();
            if (cur.isEmpty()) sb.append(s);
            else if (!java.util.Arrays.asList(cur.split(" \\| ")).contains(s)) sb.append(" | ").append(s);
        }

        String routesLog() {
            return "uscita sub in calib: " + (subRouteSeen.length() > 0 ? subRouteSeen : subRouteStart)
                    + " (a inizio calib: " + subRouteStart + ") · uscita auto in calib: "
                    + (carRouteSeen.length() > 0 ? carRouteSeen : carRouteStart)
                    + " (a inizio calib: " + carRouteStart + ")";
        }

        void abort(String reason) {
            mic.refreshRouted();
            Live.calibLog = mic.routedInfo + " · " + routesLog() + " · " + reason;
            mic.stopAndJoin();
            fail(reason);
        }

        void finishAsync(Callback cb) {
            Live.calibStatus = "Analisi in corso…";
            new Thread(() -> {
                try {
                    mic.refreshRouted();
                    mic.stopAndJoin();
                    String micLog = mic.routedInfo;
                    if (mic.error != null) {
                        Live.calibLog = micLog + " · " + routesLog() + " · errore: " + mic.error;
                        fail(mic.error);
                        return;
                    }
                    int mLen = mic.len;
                    if (mLen < rate * 2) {
                        Live.calibLog = micLog + " · " + routesLog() + " · registrazione troppo corta (" + mLen + " campioni)";
                        fail("Registrazione microfono troppo corta: riprova");
                        return;
                    }
                    // 1.28: mic level diagnostics (RMS / peak) to tell real sound from digital silence
                    double sq = 0; int peak = 0;
                    for (int i = 0; i < mLen; i++) {
                        int v = mic.buf[i];
                        sq += (double) v * v;
                        int av = Math.abs(v);
                        if (av > peak) peak = av;
                    }
                    double rms = Math.sqrt(sq / mLen);
                    String lvl = String.format(Locale.ITALY, "livello mic: RMS %.0f · picco %d (%.1f%%)", rms, peak, peak * 100.0 / 32768.0);
                    long micStartNs = mic.computeMicStartNs();
                    ChannelResult carRes = analyzeChannel(mic.buf, mLen, micStartNs, carSendNs,
                            SEARCH_WIRED_MIN_MS, SEARCH_WIRED_MAX_MS, rate, CAR_F0_HZ, CAR_F1_HZ);
                    ChannelResult subRes = analyzeChannel(mic.buf, mLen, micStartNs, subSendNs,
                            wifiMode ? SEARCH_WIFI_SUB_MIN_MS : SEARCH_WIRED_MIN_MS,
                            wifiMode ? SEARCH_WIFI_SUB_MAX_MS : SEARCH_WIRED_MAX_MS, rate, F0_HZ, F1_HZ);
                    Live.calibLog = micLog + " · " + routesLog() + " · " + lvl
                            + String.format(Locale.ITALY, " · auto: %s %.0f ms (SNR %.1f, validi %d/3) · sub: %s %.0f ms (SNR %.1f, validi %d/3)",
                            carRes.ok ? "ok" : "non sentito", carRes.latencyMs, carRes.minSnr, carRes.validCount,
                            subRes.ok ? "ok" : "non sentito", subRes.latencyMs, subRes.minSnr, subRes.validCount)
                            + " · impulsi auto [" + carRes.pulses + "] · impulsi sub [" + subRes.pulses + "]";

                    if (peak < 8) {
                        fail("Il microfono non riceve suono" + (mic.routedBuiltin ? "" : " (ingresso non interno)") + ": vedi Debug");
                        return;
                    }
                    if (!carRes.ok && !subRes.ok) {
                        fail("Non ho sentito né auto né sub: alza il volume e riprova");
                        return;
                    }
                    if (!carRes.ok) {
                        fail("Non ho sentito bene l'auto: alza il volume e riprova");
                        return;
                    }
                    double tSubEff;
                    if (!subRes.ok) {
                        // 1.32: wired sub not heard (e.g. USB-C muted while the mic is open): estimate its latency
                        // from the normal subTr output buffer + a small constant DAC/cable delay.
                        if (!wifiMode && wiredSubOutMs >= 0 && carRes.ok) {
                            tSubEff = wiredSubOutMs + WIRED_DAC_EST_MS;
                            if (!Live.calibGuardNote.isEmpty()) Live.calibLog += " · guardia 1.34: " + Live.calibGuardNote;
                            subFallbackUsed = true;
                            Live.calibLog += String.format(Locale.ITALY,
                                    " · ripiego sub cablato: buffer uscita sub %d ms + %.0f ms = %.0f ms (sub non sentito dal microfono)",
                                    wiredSubOutMs, WIRED_DAC_EST_MS, tSubEff);
                        } else {
                            fail("Non ho sentito bene il sub: alza il volume sub e riprova");
                            return;
                        }
                    } else {
                        tSubEff = subRes.latencyMs;
                        if (tempMediaUsed && calSubOutMs >= 0 && wiredSubOutMs >= 0) {
                            tSubEff = subRes.latencyMs - calSubOutMs + wiredSubOutMs;
                            Live.calibLog += String.format(Locale.ITALY,
                                    " · sub su traccia ALARM temporanea: %.0f ms corretto per buffer %d -> %d ms = %.0f ms",
                                    subRes.latencyMs, calSubOutMs, wiredSubOutMs, tSubEff);
                        }
                    }

                    int dNew = computeDelayMs(carRes.latencyMs, tSubEff, wifiMode, hqMode, kMs);
                    DebugLogger.event("CALIB_DONE", String.format(Locale.US,
                            "mic=%s; routes=%s; subPk=%d carPk=%d; auto %s %.1fms snr %.1f n=%d [%s]; sub %s %.1fms snr %.1f n=%d [%s]; fallback=%b wiredSubOut=%d calSubOut=%d tSubEff=%.1f; diff=%.1f; delay=%d%s",
                            mic.routedInfo, routesLog(), subPeakWritten, carPeakWritten, carRes.ok ? "ok" : "ko", carRes.latencyMs, carRes.minSnr, carRes.validCount, carRes.pulses,
                            subRes.ok ? "ok" : "ko", subRes.latencyMs, subRes.minSnr, subRes.validCount, subRes.pulses,
                            subFallbackUsed, wiredSubOutMs, calSubOutMs, tSubEff, carRes.latencyMs - tSubEff, dNew,
                            Live.calibGuardNote.isEmpty() ? "" : "; guardia: " + Live.calibGuardNote));
                    if (cb != null) cb.onSuccess(dNew, carRes.latencyMs, tSubEff);
                    Live.calibRunning = false;
                    Live.calibOk = 1;
                    if (subFallbackUsed) {
                        Live.calibStatus = String.format(Locale.ITALY,
                                "Calibrato: %+d ms (auto %.0f ms, sub stimato %.0f ms)", dNew, carRes.latencyMs, tSubEff);
                    } else {
                        Live.calibStatus = String.format(Locale.ITALY,
                                "Calibrato: %+d ms (auto %.0f ms, sub %.0f ms)", dNew, carRes.latencyMs, tSubEff);
                    }
                    return;
                } catch (Throwable t) {
                    fail("Errore analisi: " + t.getMessage());
                }
            }, "sub-calib-analyze").start();
        }
    }

    private AutoCalib() {}
}
