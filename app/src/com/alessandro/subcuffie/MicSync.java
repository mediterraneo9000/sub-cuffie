package com.alessandro.subcuffie;

import android.content.Context;
import android.os.SystemClock;
import java.util.Arrays;
import java.util.Locale;

/**
 * 1.44: calibrazione deriva e micro-correzione automatica tramite microfono USB-C (condiviso con AutoVol).
 *
 * Confronta l'inviluppo >500 Hz (acuti/transienti, risoluzione 1 ms) del segnale catturato (Spotify)
 * con quello ripreso dal microfono vicino alle casse della C-HR tramite cross-correlazione normalizzata (Pearson r).
 *
 * CONVENZIONE DEI SEGNI (verificata rispetto a SubService):
 * - x(t) = inviluppo >500 Hz della cattura (Spotify, PRIMA di DelayLine dlSub).
 * - y(t) = inviluppo >500 Hz del microfono USB-C (casse C-HR).
 * - La correlazione R(lag) = corr(x(t - lag), y(t)) ha il picco a lag = measuredLagMs > 0 quando y(t)
 *   arriva measuredLagMs DOPO x(t).
 * - driftMs = measuredLagMs - refLagMs:
 *     * driftMs > 0 => l'audio dell'auto ritarda di piu' rispetto alla cattura (quindi rispetto al sub)
 *                      => per riallineare bisogna RITARDARE il sub => autoSyncOffsetMs si muove verso +driftMs.
 *     * driftMs < 0 => la cattura/sub ritarda di piu' rispetto all'auto (o l'auto anticipa)
 *                      => per riallineare bisogna ANTICIPARE il sub => autoSyncOffsetMs si muove verso +driftMs (negativo).
 * - In SubService, d = Live.delayMs + MicSync.offsetMs(): aumentare d aumenta subDelay (ritarda il sub),
 *   diminuire d riduce subDelay (anticipa il sub). Quindi targetOffset = clamp(medianDriftMs, -40, +40)
 *   e' esattamente feedforward ad anello aperto (spostare dlSub non modifica x(t) ne' y(t) >500 Hz).
 */
final class MicSync {
    private static final String KEY_ENABLED = "auto_sync_enabled";

    private static final int RING_SIZE = 4096; // 4.096 s @ 1 ms
    private static final int RING_MASK = RING_SIZE - 1;

    private static final int WIN_MS = 1600;    // finestra di correlazione 1.6 s
    private static final int LAG_MIN = -100;   // 1.55: -100 ms .. +1200 ms (wide enough for high-latency AA/BT)
    private static final int LAG_MAX = 1200;
    private static final int NUM_LAGS = LAG_MAX - LAG_MIN + 1;

    private static final float MIN_CORR = 0.18f;
    private static final float MIN_PEAK_OVER_MED = 0.10f;
    private static final float MIN_CAP_RMS = 120f;
    private static final float MIN_MIC_RMS = 20f;

    private static final int DEADBAND_MS = 2;
    private static final int MAX_OFFSET_MS = 40;
    private static final long NUDGE_INTERVAL_MS = 3000L;
    private static final int REF_LOCK_COUNT = 6;   // 1.60: lock con 5 concordi su ultime 6
    private static volatile Context appCtx;   // 1.60: per salvare il ritardo auto-applicato

    private static volatile boolean enabled = false;
    private static volatile boolean workerRunning = false;
    private static Thread worker;

    // Ring buffer cattura (scritto solo dal thread audio di SubService)
    private static final float[] capRing = new float[RING_SIZE];
    private static volatile long capLatestMs = -1;
    private static volatile long capStartMs = -1;
    private static int capRate = 0;
    private static float capHpA = 0.938f;
    private static float capPx = 0f, capPy = 0f;
    private static double capAccSq = 0.0;
    private static int capAccCount = 0;
    private static long capTotalMs = 0;
    private static boolean capClockPrimed = false;
    private static double capAnchorMs = 0.0;
    private static long capLastWriteMs = -1;

    // Ring buffer microfono (scritto solo dal thread mic condiviso di AutoVol)
    private static final float[] micRing = new float[RING_SIZE];
    private static volatile long micLatestMs = -1;
    private static volatile long micStartMs = -1;
    private static long micTotalMs = 0;
    private static boolean micClockPrimed = false;
    private static double micAnchorMs = 0.0;
    private static long micLastWriteMs = -1;

    // Stato stima & correzione
    private static volatile boolean hasLag = false;
    private static volatile int lastLagMs = 0;
    private static volatile boolean hasRef = false;
    private static volatile int refLagMs = 0;
    private static volatile int lastDriftMs = 0;
    private static volatile int medianDriftMs = 0;
    private static volatile float lastCorr = 0f;
    private static volatile int autoSyncOffsetMs = 0;
    private static volatile String state = "SPENTO";

    // Buffer per lock iniziale e filtro mediano a 5 campioni (usati sotto syncLock)
    private static final Object syncLock = new Object();
    private static final int[] refBuf = new int[REF_LOCK_COUNT];
    private static int refBufN = 0;
    private static int refBufIdx = 0;          // 1.45: ultime 4 letture accettate (rolling)
    private static final int[] lagHist = new int[5];
    private static int lagHistN = 0, lagHistIdx = 0;
    private static int jumpLag = 0, jumpN = 0; // 1.45: salto reale solo con 3 letture consecutive concordi
    private static final int[] driftBuf = new int[5];
    private static int driftBufN = 0;
    private static int driftBufIdx = 0;
    private static long lastNudgeMs = 0;
    private static long lastConfidentMs = 0;
    // 1.62: ri-allineamento automatico sui salti grandi e stabili (> +-20 ms da refLagMs)
    private static final int JUMP_THRESHOLD_MS = 20;
    private static final int[] jumpBuf = new int[REF_LOCK_COUNT];
    private static int jumpBufN = 0, jumpBufIdx = 0;

    private MicSync() {}

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int median(int[] a, int n) {
        int[] tmp = new int[n];
        System.arraycopy(a, 0, tmp, 0, n);
        Arrays.sort(tmp);
        return tmp[n / 2];
    }

    static void load(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        enabled = Prefs.raw(ctx).getBoolean(KEY_ENABLED, false);
        if (!enabled) {
            autoSyncOffsetMs = 0;
            state = "SPENTO";
        }
    }

    /** 1.60: dopo il lock a 5 misure concordi applica da solo il ritardo iniziale (solo Android Auto). */
    private static void autoApplyInitial() {
        if (Live.state != 8 || Live.wifiActive) return;
        int subOut = Live.subOutMs;
        if (subOut < 0) return;
        int ref = refLagMs;
        int targetDelay = Math.max(0, Math.min(2000, ref - subOut));
        if (targetDelay == Live.delayMs) return;
        Live.delayMs = targetDelay;
        Live.delayChangedMs = SystemClock.elapsedRealtime();
        Live.delayDirty = true;
        autoSyncOffsetMs = 0;
        Context c = appCtx;
        if (c != null) {
            try { Prefs.save(c); } catch (Throwable ignored) {}
        }
        DebugLogger.event("MIC_SYNC", "AUTO_APPLY ref_ms=" + ref + " sub_out_ms=" + subOut + " delay_ms=" + targetDelay);
    }

    static boolean isEnabled() { return enabled; }
    /** 1.55: MicSync runs only in st=8 (Android Auto); in st=7 (BT HQ) wiredSync holds sync without opening the mic. */
    static boolean isActiveForState() { return enabled && Live.state == 8; }
    static boolean isWorkerRunning() { return workerRunning; }

    /** Offset live applicato in SubService (0 esatto quando spento o fuori da st=8). */
    static int offsetMs() {
        return isActiveForState() ? autoSyncOffsetMs : 0;
    }

    static synchronized void setEnabled(Context ctx, boolean on) {
        enabled = on;
        Prefs.raw(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
        if (on) {
            UsbMicTest.stop();
            resetBaselineInternal("AVVIO");
            AutoVol.refreshMic(ctx);
            if (Live.running && isActiveForState()) startWorker();
        } else {
            stopWorker();
            autoSyncOffsetMs = 0;
            state = "SPENTO";
            clearLiveSync();
            AutoVol.refreshMic(ctx);
        }
        DebugLogger.event("MIC_SYNC", on ? "ENABLED" : "DISABLED offset_ms=0");
    }

    static synchronized void syncWithService(Context ctx, boolean serviceRunning) {
        load(ctx);
        if (serviceRunning && isActiveForState() && !UsbMicTest.active) {
            resetBaselineInternal("ATTESA");
            startWorker();
        } else {
            stopWorker();
            if (!enabled || !isActiveForState()) autoSyncOffsetMs = 0;
        }
    }

    /** Chiamato dal tasto rapido Riallinea: azzera offset e riferimento così riaggancia pulito. */
    static void resetForRealign() {
        synchronized (syncLock) {
            autoSyncOffsetMs = 0;
            hasRef = false;
            hasLag = false;
            refBufN = 0; refBufIdx = 0; lagHistN = 0; lagHistIdx = 0; jumpN = 0;
            driftBufN = 0;
            driftBufIdx = 0;
            jumpBufN = 0; jumpBufIdx = 0;   // 1.62
            lastDriftMs = 0;
            medianDriftMs = 0;
            lastCorr = 0f;
            lastNudgeMs = 0;
            state = enabled ? "RIALLINEO" : "SPENTO";
            clearLiveSync();
        }
        resetCaptureState();
        resetMicState();
        DebugLogger.event("MIC_SYNC", "RESET_REALIGN offset_ms=0");
    }

    /** Tasto "Azzera correzione": riporta autoSyncOffsetMs a 0 ms mantenendo il riferimento. */
    static void resetOffset() {
        synchronized (syncLock) {
            autoSyncOffsetMs = 0;
            lastNudgeMs = SystemClock.elapsedRealtime();
        }
        DebugLogger.event("MIC_SYNC", "RESET_OFFSET offset_ms=0");
    }

    /** Tasto "Fissa sync attuale": fissa il lag stabile corrente come riferimento 0 ms di deriva. */
    static boolean lockCurrentAsRef() {
        synchronized (syncLock) {
            long now = SystemClock.elapsedRealtime();
            if (!enabled || !hasLag || (now - lastConfidentMs > 10000L)) {
                return false;
            }
            refLagMs = lastLagMs;
            hasRef = true;
            refBufN = REF_LOCK_COUNT;
            driftBufN = 0;
            driftBufIdx = 0;
            jumpBufN = 0; jumpBufIdx = 0;   // 1.62
            lastDriftMs = 0;
            medianDriftMs = 0;
            autoSyncOffsetMs = 0;
            lastNudgeMs = now;
            state = "OK";
            DebugLogger.event("MIC_SYNC", "LOCK_REF ref_ms=" + refLagMs + " offset_ms=0");
            return true;
        }
    }

    static String statusLine() {
        String lagStr = hasLag ? (lastLagMs + " ms") : "-- ms";
        String refStr = hasRef ? (refLagMs + " ms") : "-- ms";
        String driftStr = (hasLag && hasRef)
                ? ((medianDriftMs > 0 ? "+" : "") + medianDriftMs + " ms")
                : "-- ms";
        String corrStr = hasLag || lastCorr > 0.01f
                ? String.format(Locale.US, "%.2f", lastCorr)
                : "--";
        int off = offsetMs();
        String offStr = (off > 0 ? "+" : "") + off + " ms";

        if (!enabled) {
            return "Spento · Offset: 0 ms";
        }
        if (UsbMicTest.active) {
            return "In pausa (Test mic USB-C attivo in Debug)";
        }
        if (!Live.running) {
            return "Pronto (avvia Sub Cuffie) · Offset: 0 ms";
        }
        if (Live.state != 8) {
            return "In pausa in BT HQ (usa Sync cavo) · Offset: 0 ms";
        }
        String extra = "";
        if ("PAUSA".equals(state)) extra = " · Pausa musica";
        else if ("ATTESA".equals(state) || "AGGANCIO".equals(state)) extra = " · Aggancio…";
        else if ("NO_LOCK".equals(state)) extra = " · Segnale debole";
        return "Lag: " + lagStr + " | Rif: " + refStr + " | Deriva: " + driftStr
                + " | Corr: " + corrStr + " | Offset: " + offStr + extra;
    }

    private static void resetBaselineInternal(String st) {
        synchronized (syncLock) {
            hasRef = false;
            hasLag = false;
            refBufN = 0; refBufIdx = 0; lagHistN = 0; lagHistIdx = 0; jumpN = 0;
            driftBufN = 0;
            driftBufIdx = 0;
            jumpBufN = 0; jumpBufIdx = 0;   // 1.62
            lastDriftMs = 0;
            medianDriftMs = 0;
            lastCorr = 0f;
            autoSyncOffsetMs = 0;
            lastNudgeMs = 0;
            state = st;
            clearLiveSync();
        }
        resetCaptureState();
        resetMicState();
    }

    private static void clearLiveSync() {
        Live.micLagMs = -1;
        Live.micCorr = 0f;
        Live.micSyncLocked = false;
        Live.micLagAtMs = 0L;
    }

    private static void resetCaptureState() {
        capLatestMs = -1;
        capStartMs = -1;
        capPx = 0f;
        capPy = 0f;
        capAccSq = 0.0;
        capAccCount = 0;
        capTotalMs = 0;
        capClockPrimed = false;
        capLastWriteMs = -1;
    }

    private static void resetMicState() {
        micLatestMs = -1;
        micStartMs = -1;
        micTotalMs = 0;
        micClockPrimed = false;
        micLastWriteMs = -1;
    }

    /**
     * Hook leggerissimo sul thread audio di SubService (zero allocazioni).
     * Chiamato solo quando MicSync.isEnabled() e' true.
     * buf[start .. start+len) e' PCM stereo 16-bit interleaved a sample rate 'rate'.
     */
    static void pushCapturePcm(short[] buf, int start, int len, int rate, long nowMs) {
        if (!enabled || len <= 1 || rate < 8000) return;
        if (rate != capRate) {
            capRate = rate;
            float rc = 1.0f / (2.0f * (float) Math.PI * 505.0f);
            float dt = 1.0f / rate;
            capHpA = rc / (rc + dt);
            capPx = 0f;
            capPy = 0f;
            capAccSq = 0.0;
            capAccCount = 0;
        }
        final int framesPerMs = rate / 1000;
        if (framesPerMs <= 0) return;
        final float a = capHpA;
        float px = capPx, py = capPy;
        double accSq = capAccSq;
        int accN = capAccCount;

        int totalFrames = len / 2;
        int producedMs = (accN + totalFrames) / framesPerMs;
        if (producedMs <= 0) {
            for (int i = start; i + 1 < start + len; i += 2) {
                float x = 0.5f * (buf[i] + buf[i + 1]);
                float y = a * (py + x - px);
                px = x; py = y;
                accSq += y * y;
                accN++;
            }
            capPx = px; capPy = py; capAccSq = accSq; capAccCount = accN;
            return;
        }

        // Ancora il clock del flusso cattura a SystemClock.elapsedRealtime() con PLL dolce
        long endSampleMs = capTotalMs + producedMs;
        if (!capClockPrimed) {
            capAnchorMs = nowMs - endSampleMs;
            capClockPrimed = true;
        } else {
            double err = (nowMs - endSampleMs) - capAnchorMs;
            if (Math.abs(err) > 50.0) {
                capAnchorMs = nowMs - endSampleMs;
            } else {
                capAnchorMs += 0.02 * err;
            }
        }

        for (int i = start; i + 1 < start + len; i += 2) {
            float x = 0.5f * (buf[i] + buf[i + 1]);
            float y = a * (py + x - px);
            px = x; py = y;
            accSq += y * y;
            accN++;
            if (accN >= framesPerMs) {
                float rms = (float) Math.sqrt(accSq / accN);
                capTotalMs++;
                long tMs = Math.round(capAnchorMs + capTotalMs);
                writeRing(capRing, tMs, rms, true);
                accSq = 0.0;
                accN = 0;
            }
        }
        capPx = px;
        capPy = py;
        capAccSq = accSq;
        capAccCount = accN;
    }

    /**
     * Hook dal thread microfono condiviso di AutoVol (zero allocazioni).
     * msRms[0..count) contiene i bucket RMS >500 Hz da 1 ms appena letti dal mic USB-C.
     */
    static void pushMicChunk(float[] msRms, int count, long nowMs) {
        if (!enabled || count <= 0) return;
        long endSampleMs = micTotalMs + count;
        if (!micClockPrimed) {
            micAnchorMs = nowMs - endSampleMs;
            micClockPrimed = true;
        } else {
            double err = (nowMs - endSampleMs) - micAnchorMs;
            if (Math.abs(err) > 50.0) {
                micAnchorMs = nowMs - endSampleMs;
            } else {
                micAnchorMs += 0.02 * err;
            }
        }
        for (int k = 0; k < count; k++) {
            micTotalMs++;
            long tMs = Math.round(micAnchorMs + micTotalMs);
            writeRing(micRing, tMs, msRms[k], false);
        }
    }

    private static void writeRing(float[] ring, long tMs, float val, boolean isCap) {
        long last = isCap ? capLastWriteMs : micLastWriteMs;
        if (last >= 0 && tMs > last + 1 && tMs - last <= 8) {
            // Riempie eventuali buchi di 1-2 ms dovuti al micro-PLL
            for (long t = last + 1; t < tMs; t++) {
                ring[(int) (t & RING_MASK)] = val;
            }
        }
        ring[(int) (tMs & RING_MASK)] = val;
        if (isCap) {
            if (capStartMs < 0) capStartMs = tMs;
            capLastWriteMs = tMs;
            capLatestMs = tMs;
        } else {
            if (micStartMs < 0) micStartMs = tMs;
            micLastWriteMs = tMs;
            micLatestMs = tMs;
        }
    }

    private static synchronized void startWorker() {
        if (workerRunning) return;
        workerRunning = true;
        worker = new Thread(MicSync::workerLoop, "MicSync");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY + 1);
        worker.start();
    }

    static synchronized void stopWorker() {
        workerRunning = false;
        synchronized (syncLock) { jumpBufN = 0; jumpBufIdx = 0; }   // 1.62
        Thread t = worker;
        worker = null;
        if (t != null) {
            t.interrupt();
            try { t.join(300); } catch (InterruptedException ignored) {}
        }
    }

    private static void workerLoop() {
        final int capLen = WIN_MS + LAG_MAX - LAG_MIN; // 1600 + 700 = 2300 (ring 4096 ms)
        final float[] rawCap = new float[capLen];
        final float[] rawMic = new float[WIN_MS];
        final float[] featCap = new float[capLen];
        final float[] featMic = new float[WIN_MS];
        final double[] prefX = new double[capLen + 1];
        final double[] prefX2 = new double[capLen + 1];
        final float[] corrVals = new float[NUM_LAGS];
        final float[] bgVals = new float[NUM_LAGS];

        while (workerRunning && enabled) {
            try {
                Thread.sleep(1200);
            } catch (InterruptedException e) {
                if (!workerRunning || !enabled) break;
            }
            if (!workerRunning || !enabled) break;

            long cEnd = capLatestMs;
            long mEnd = micLatestMs;
            long now = SystemClock.elapsedRealtime();

            if (cEnd < 0 || mEnd < 0 || !AutoVol.isActive()) {
                state = "ATTESA";
                continue;
            }
            long endMs = Math.min(cEnd, mEnd) - 20;
            if (Math.abs(cEnd - mEnd) > 400 || (now - endMs) > 600) {
                state = "ATTESA";
                continue;
            }
            long needStartCap = endMs - WIN_MS + 1 - LAG_MAX;
            long needStartMic = endMs - WIN_MS + 1;
            if (capStartMs < 0 || micStartMs < 0 || needStartCap < capStartMs + 20 || needStartMic < micStartMs + 20) {
                state = "ATTESA";
                continue;
            }

            // Copia snapshot dai ring buffer
            double capSum = 0, micSum = 0;
            for (int i = 0; i < capLen; i++) {
                float v = capRing[(int) ((needStartCap + i) & RING_MASK)];
                rawCap[i] = v;
                if (i >= LAG_MAX && i < LAG_MAX + WIN_MS) capSum += v;
            }
            for (int i = 0; i < WIN_MS; i++) {
                float v = micRing[(int) ((needStartMic + i) & RING_MASK)];
                rawMic[i] = v;
                micSum += v;
            }
            float capMean = (float) (capSum / WIN_MS);
            float micMean = (float) (micSum / WIN_MS);

            if (Live.inRms < 250 || capMean < MIN_CAP_RMS || micMean < MIN_MIC_RMS) {
                state = "PAUSA";
                DebugLogger.event("MIC_SYNC", String.format(Locale.US,
                        "lag_ms=- ref_ms=%s drift_ms=%d corr=0.00 offset_ms=%d state=PAUSA cap=%.0f mic=%.0f",
                        hasRef ? String.valueOf(refLagMs) : "-", medianDriftMs, autoSyncOffsetMs, capMean, micMean));
                continue;
            }

            // Feature transienti >500 Hz: inviluppo con media mobile 50 ms sottratta (rimuove rumore stradale stazionario)
            // 1.45: media mobile 5 ms (riverbero abitacolo), risoluzione picco sempre 1 ms
            smooth5(rawCap, featCap, capLen); System.arraycopy(featCap, 0, rawCap, 0, capLen);
            smooth5(rawMic, featMic, WIN_MS); System.arraycopy(featMic, 0, rawMic, 0, WIN_MS);
            highPassEnvelope(rawCap, featCap, capLen, 50);
            highPassEnvelope(rawMic, featMic, WIN_MS, 50);

            // Media zero e varianza su featMic (fisso per tutti i lag)
            double mMean = 0;
            for (int i = 0; i < WIN_MS; i++) mMean += featMic[i];
            mMean /= WIN_MS;
            double sumY2 = 0;
            for (int i = 0; i < WIN_MS; i++) {
                float v = (float) (featMic[i] - mMean);
                featMic[i] = v;
                sumY2 += v * v;
            }
            if (sumY2 < 1e-3) {
                state = "NO_LOCK";
                continue;
            }

            // Somme prefisse su featCap per varianza O(1) a ogni lag
            prefX[0] = 0;
            prefX2[0] = 0;
            for (int i = 0; i < capLen; i++) {
                double v = featCap[i];
                prefX[i + 1] = prefX[i] + v;
                prefX2[i + 1] = prefX2[i] + v * v;
            }

            // Cross-correlazione normalizzata (Pearson r) per lag in [LAG_MIN, LAG_MAX]
            // Per lag L, x(t - L) inizia a index = LAG_MAX - L in featCap
            float bestR = -2f;
            int bestLag = 0;
            for (int li = 0; li < NUM_LAGS; li++) {
                int lag = LAG_MIN + li;
                int base = LAG_MAX - lag;
                double sx = prefX[base + WIN_MS] - prefX[base];
                double sx2 = prefX2[base + WIN_MS] - prefX2[base];
                double varX = sx2 - (sx * sx) / WIN_MS;
                if (varX < 1e-3) {
                    corrVals[li] = 0f;
                    continue;
                }
                double dot = 0;
                for (int i = 0; i < WIN_MS; i++) {
                    dot += featCap[base + i] * featMic[i];
                }
                float r = (float) (dot / Math.sqrt(varX * sumY2));
                corrVals[li] = r;
                if (r > bestR) {
                    bestR = r;
                    bestLag = lag;
                }
            }

            // Calcola fondo correlazione escludendo +-15 ms intorno al picco
            int bgN = 0;
            double bgSum = 0, bgSum2 = 0;
            for (int li = 0; li < NUM_LAGS; li++) {
                int lag = LAG_MIN + li;
                if (Math.abs(lag - bestLag) >= 15) {
                    float v = corrVals[li];
                    bgVals[bgN++] = v;
                    bgSum += v;
                    bgSum2 += v * v;
                }
            }
            float bgMed = 0f;
            float bgMean = 0f;
            float bgStd = 0f;
            if (bgN > 0) {
                Arrays.sort(bgVals, 0, bgN);
                bgMed = bgVals[bgN / 2];
                bgMean = (float) (bgSum / bgN);
                double bVar = Math.max(0.0, bgSum2 / bgN - bgMean * bgMean);
                bgStd = (float) Math.sqrt(bVar);
            }

            boolean confident = bestR >= MIN_CORR
                    && (bestR - bgMed) >= MIN_PEAK_OVER_MED
                    && bestR >= (bgMean + 3.5f * bgStd)
                    && bestLag > (LAG_MIN + 2)
                    && bestLag < (LAG_MAX - 2);

            lastCorr = bestR;
            Live.micCorr = bestR;

            if (!confident) {
                state = "NO_LOCK";
                DebugLogger.event("MIC_SYNC", String.format(Locale.US,
                        "lag_ms=%d ref_ms=%s drift_ms=%d corr=%.2f offset_ms=%d state=NO_LOCK bg=%.2f",
                        bestLag, hasRef ? String.valueOf(refLagMs) : "-", medianDriftMs, bestR, autoSyncOffsetMs, bgMed));
                continue;
            }

            synchronized (syncLock) {
                // 1.45: rifiuto outlier rispetto alla mediana corrente (salvo 3 letture consecutive concordi)
                if (lagHistN >= 3) {
                    int runMed = median(lagHist, lagHistN);
                    if (Math.abs(bestLag - runMed) > 20) {
                        if (jumpN > 0 && Math.abs(bestLag - jumpLag) <= 5) jumpN++; else { jumpLag = bestLag; jumpN = 1; }
                        if (jumpN < 3) {
                            state = "OUTLIER";
                            DebugLogger.event("MIC_SYNC", String.format(Locale.US,
                                    "lag_ms=%d ref_ms=%s drift_ms=%d corr=%.2f offset_ms=%d state=OUTLIER bg=%.2f",
                                    bestLag, hasRef ? String.valueOf(refLagMs) : "-", medianDriftMs, bestR, autoSyncOffsetMs, bgMed));
                            continue;
                        }
                        lagHistN = 0; lagHistIdx = 0; jumpN = 0;
                    } else {
                        jumpN = 0;
                    }
                }
                lagHist[lagHistIdx] = bestLag;
                lagHistIdx = (lagHistIdx + 1) % lagHist.length;
                if (lagHistN < lagHist.length) lagHistN++;

                lastLagMs = bestLag;
                hasLag = true;
                lastConfidentMs = now;
                Live.micLagMs = bestLag;
                Live.micSyncLocked = true;
                Live.micLagAtMs = now;

                if (!hasRef) {
                    refBuf[refBufIdx] = bestLag;
                    refBufIdx = (refBufIdx + 1) % REF_LOCK_COUNT;
                    if (refBufN < REF_LOCK_COUNT) refBufN++;
                    // 1.60: lock se almeno 5 delle ultime 6 concordano entro +-5 ms (mediana di quelle)
                    int[] agree = new int[REF_LOCK_COUNT];
                    int bestN = 0;
                    for (int a = 0; a < refBufN; a++) {
                        int[] tmp = new int[REF_LOCK_COUNT];
                        int k = 0;
                        for (int b2 = 0; b2 < refBufN; b2++) if (Math.abs(refBuf[b2] - refBuf[a]) <= 5) tmp[k++] = refBuf[b2];
                        if (k > bestN) { bestN = k; agree = tmp; }
                    }
                    if (bestN >= 5) {
                        refLagMs = median(agree, bestN);
                        hasRef = true;
                        autoApplyInitial();
                        driftBufN = 0;
                        driftBufIdx = 0;
                        lastDriftMs = 0;
                        medianDriftMs = 0;
                        lastNudgeMs = now;
                        state = "OK";
                    } else {
                        state = "AGGANCIO";
                    }
                } else {
                    // 1.62: salto grande e stabile (> +-20 ms dal riferimento, 5 concordi su ultime 6): ri-applica il ritardo
                    boolean reapplied = false;
                    if (Math.abs(bestLag - refLagMs) > JUMP_THRESHOLD_MS) {
                        jumpBuf[jumpBufIdx] = bestLag;
                        jumpBufIdx = (jumpBufIdx + 1) % REF_LOCK_COUNT;
                        if (jumpBufN < REF_LOCK_COUNT) jumpBufN++;
                        int[] jAgree = new int[REF_LOCK_COUNT];
                        int jBestN = 0;
                        for (int a = 0; a < jumpBufN; a++) {
                            int[] tmp = new int[REF_LOCK_COUNT];
                            int k = 0;
                            for (int b2 = 0; b2 < jumpBufN; b2++) if (Math.abs(jumpBuf[b2] - jumpBuf[a]) <= 5) tmp[k++] = jumpBuf[b2];
                            if (k > jBestN) { jBestN = k; jAgree = tmp; }
                        }
                        if (jBestN >= 5) {
                            int newRef = median(jAgree, jBestN);
                            if (Math.abs(newRef - refLagMs) > JUMP_THRESHOLD_MS
                                    && Live.state == 8 && !Live.wifiActive && Live.subOutMs >= 0) {
                                int oldRef = refLagMs;
                                refLagMs = newRef;
                                driftBufN = 0;
                                driftBufIdx = 0;
                                lastDriftMs = 0;
                                medianDriftMs = 0;
                                autoSyncOffsetMs = 0;
                                lastNudgeMs = now;
                                jumpBufN = 0;
                                jumpBufIdx = 0;
                                int targetDelay = Math.max(0, Math.min(2000, refLagMs - Live.subOutMs));
                                if (targetDelay != Live.delayMs) {
                                    Live.delayMs = targetDelay;
                                    Live.delayChangedMs = SystemClock.elapsedRealtime();
                                    Live.delayDirty = true;
                                    Context c = appCtx;
                                    if (c != null) {
                                        try { Prefs.save(c); } catch (Throwable ignored) {}
                                    }
                                }
                                DebugLogger.event("MIC_SYNC", "AUTO_REAPPLY old_ref_ms=" + oldRef + " ref_ms=" + refLagMs
                                        + " sub_out_ms=" + Live.subOutMs + " delay_ms=" + targetDelay);
                                state = "OK";
                                reapplied = true;
                            }
                        }
                    } else {
                        jumpBufN = 0;
                        jumpBufIdx = 0;
                    }
                    if (!reapplied) {
                    int rawDrift = bestLag - refLagMs;
                    lastDriftMs = rawDrift;
                    driftBuf[driftBufIdx] = rawDrift;
                    driftBufIdx = (driftBufIdx + 1) % driftBuf.length;
                    if (driftBufN < driftBuf.length) driftBufN++;
                    int med = median(driftBuf, driftBufN);
                    medianDriftMs = med;

                    // Deadband +-2 ms + rate limit +-1 ms ogni 3 s + clamp +-40 ms
                    int target = (Math.abs(med) <= DEADBAND_MS) ? 0 : clamp(med, -MAX_OFFSET_MS, MAX_OFFSET_MS);
                    if (now - lastNudgeMs >= NUDGE_INTERVAL_MS) {
                        if (target == 0) {
                            if (autoSyncOffsetMs != 0 && Math.abs(med) <= 1) {
                                autoSyncOffsetMs += (autoSyncOffsetMs > 0) ? -1 : 1;
                                lastNudgeMs = now;
                            }
                        } else if (Math.abs(target - autoSyncOffsetMs) > DEADBAND_MS) {
                            autoSyncOffsetMs += (target > autoSyncOffsetMs) ? 1 : -1;
                            autoSyncOffsetMs = clamp(autoSyncOffsetMs, -MAX_OFFSET_MS, MAX_OFFSET_MS);
                            lastNudgeMs = now;
                        }
                    }
                    state = "OK";
                    }
                }
            }

            DebugLogger.event("MIC_SYNC", String.format(Locale.US,
                    "lag_ms=%d ref_ms=%s drift_ms=%d corr=%.2f offset_ms=%d state=%s",
                    lastLagMs, hasRef ? String.valueOf(refLagMs) : "-", medianDriftMs, bestR, autoSyncOffsetMs, state));
        }
    }

    /** 1.45: media mobile centrata 5 ms. */
    private static void smooth5(float[] in, float[] out, int n) {
        for (int i = 0; i < n; i++) {
            int lo = Math.max(0, i - 2), hi = Math.min(n - 1, i + 2);
            float s = 0f;
            for (int j = lo; j <= hi; j++) s += in[j];
            out[i] = s / (hi - lo + 1);
        }
    }

    /** Sottrae la media mobile locale (win ms) dall'inviluppo RMS per isolare transienti e acuti. */
    private static void highPassEnvelope(float[] in, float[] out, int n, int win) {
        int half = win / 2;
        double sum = 0;
        int curLo = 0, curHi = -1;
        for (int i = 0; i < n; i++) {
            int wantLo = Math.max(0, i - half);
            int wantHi = Math.min(n - 1, i + half);
            while (curHi < wantHi) sum += in[++curHi];
            while (curLo < wantLo) sum -= in[curLo++];
            float localMean = (float) (sum / (curHi - curLo + 1));
            out[i] = in[i] - localMean;
        }
    }
}
