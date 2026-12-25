package com.alessandro.subcuffie;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.util.Locale;

/**
 * 1.43: seguivolume automatico C-HR tramite microfono cuffietta USB-C (o mic predefinito).
 * 1.44: condivide lo stesso singolo AudioRecord USB-C anche con MicSync (auto-sync deriva).
 * Filtra >500 Hz per ignorare i bassi del sub, confronta con Live.inRms e modula dolcemente il sub.
 */
final class AutoVol {
    static final float DEFAULT_REF = 0.088f;
    static final float MIN_REF = 0.003f;
    static final float MAX_REF = 0.80f;

    private static final String KEY_ENABLED = "auto_vol_enabled";
    private static final String KEY_REF = "auto_vol_ref_v4";
    /** 1.57: riferimento 100% calibrato (manuale o appreso). Chiave nuova: da 1.56 si riparte non calibrati. */
    private static final String KEY_CALIBRATED = "auto_vol_cal_v4";
    /** 1.57: tetto moltiplicatore (era 1.40) per non far clippare JBL/USB-C. */
    static final float MAX_MULT = 1.25f;
    /** 1.57: frame rapporto = 100 ms (volWindow = sr/10) -> 40 frame validi = 4 s di musica. */
    private static final int AUTO_CAL_FRAME_MS = 100;
    private static final int AUTO_CAL_FRAMES = 4000 / AUTO_CAL_FRAME_MS;
    private static volatile boolean calibrated = true;
    private static volatile double autoCalSum = 0;
    private static volatile int autoCalCount = 0;

    private static volatile boolean enabled = false;
    private static volatile float refRatio = DEFAULT_REF;

    private static volatile boolean active = false;
    private static volatile boolean paused = false;
    private static volatile boolean hasRatio = false;
    private static volatile float smoothRatio = DEFAULT_REF;
    private static volatile float currentMult = 1.0f;
    private static volatile int rawRms = 0;
    private static volatile int midRms = 0;
    private static volatile String devName = "-";
    private static volatile String lastError = "";

    /** 1.45: true solo quando l'uscita sub suona stabile da ~1.5 s (gestito da SubService). */
    static volatile boolean outputReady = false;

    private static AudioRecord rec;

    /** 1.61: recupero automatico del microfono interno silenziato da Android (PCM esatto 0). */
    private static final long SILENCE_FREEZE_MS = 1000L;
    private static final long SILENCE_REOPEN_MS = 5000L;
    private static final long REOPEN_MIN_GAP_MS = 8000L;
    private static volatile boolean micSilenced = false;
    private static volatile Context prefsCtx;
    private static Thread th;

    private AutoVol() {}

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float median3(float a, float b, float c) {
        if (a > b) { float t = a; a = b; b = t; }
        if (b > c) { float t = b; b = c; c = t; }
        if (a > b) { float t = a; a = b; b = t; }
        return b;
    }

    static void load(Context ctx) {
        SharedPreferences sp = Prefs.raw(ctx);
        enabled = sp.getBoolean(KEY_ENABLED, false);
        refRatio = clamp(sp.getFloat(KEY_REF, DEFAULT_REF), MIN_REF, MAX_REF);
        calibrated = sp.getBoolean(KEY_CALIBRATED, true);
    }

    static boolean isCalibrated() { return calibrated; }

    static boolean isEnabled() { return enabled; }
    static boolean isActive() { return active; }
    static boolean needsMic() { return enabled || MicSync.isActiveForState(); }   // 1.55: no mic in st=7 when AutoVol is off
    static float refRatio() { return refRatio; }
    static float lastRatio() { return smoothRatio; }

    /** Moltiplicatore live per l'uscita sub (1.0f esatto quando il volume dinamico e' spento/bloccato). */
    static float mult() {
        return (enabled && active) ? currentMult : 1.0f;
    }

    static synchronized void setEnabled(Context ctx, boolean on) {
        enabled = on;
        Prefs.raw(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
        if (on) {
            UsbMicTest.stop();
            if (Live.running) start(ctx);
        } else {
            currentMult = 1.0f;
            paused = false;
            if (!needsMic()) stop();
        }
    }

    /** 1.44: chiamato da MicSync quando cambia auto_sync_enabled per condividere lo stesso AudioRecord. */
    static synchronized void refreshMic(Context ctx) {
        if (needsMic() && !UsbMicTest.active) {
            if (Live.running) start(ctx);
        } else {
            stop();
        }
    }

    static synchronized void syncWithService(Context ctx, boolean serviceRunning) {
        load(ctx);
        MicSync.load(ctx);
        if (serviceRunning && needsMic() && !UsbMicTest.active) {
            start(ctx);
        } else if (!serviceRunning || !needsMic()) {
            stop();
        }
    }

    static synchronized boolean calibrateNow(Context ctx) {
        if (!enabled || !active || !hasRatio || smoothRatio < MIN_REF) return false;
        refRatio = clamp(smoothRatio, MIN_REF, MAX_REF);
        currentMult = 1.0f;
        calibrated = true;
        autoCalSum = 0;
        autoCalCount = 0;
        Prefs.raw(ctx).edit().putFloat(KEY_REF, refRatio).putBoolean(KEY_CALIBRATED, true).apply();
        DebugLogger.event("AUTO_VOL", String.format(Locale.US, "CALIB ref=%.3f", refRatio));
        return true;
    }

    static synchronized void resetRef(Context ctx) {
        refRatio = DEFAULT_REF;
        calibrated = true;
        currentMult = 1.0f;
        autoCalSum = 0;
        autoCalCount = 0;
        Prefs.raw(ctx).edit().putFloat(KEY_REF, refRatio).putBoolean(KEY_CALIBRATED, true).apply();
        DebugLogger.event("AUTO_VOL", "RESET ref=0.088");
    }

    static String statusLine() {
        if (!enabled) return "Bloccato (volume sub fisso 100%)";
        if (UsbMicTest.active) return "In pausa (Test mic USB-C attivo in Debug)";
        if (!Live.running) {
            return String.format(Locale.US, "Pronto (avvia Sub Cuffie · rif %.3f)", refRatio);
        }
        if (!active) {
            return lastError.isEmpty() ? "In avvio..." : "Errore mic: " + lastError;
        }
        int pct = Math.round(currentMult * 100f);
        if (paused) {
            return String.format(Locale.US, "In pausa (sub fermo a ×%d%%) · Mic: %s", pct, devName);
        }
        if (!calibrated) {
            int left = Math.max(0, (AUTO_CAL_FRAMES - autoCalCount) * AUTO_CAL_FRAME_MS + 999) / 1000;
            return String.format(Locale.US, "Apprendo 100%%... (%ds) · Mic: %s", left, devName);
        }
        return String.format(Locale.US, "Mic: %s · rap %.3f / rif %.3f → ×%d%%",
                devName, smoothRatio, refRatio, pct);
    }

    static synchronized void start(Context ctx) {
        if (active || !needsMic()) return;
        if (!outputReady) {   // 1.45: mai aprire il mic USB-C prima che l'uscita sub sia stabile
            DebugLogger.event("AUTO_VOL", "DEFER attendo uscita sub stabile");
            return;
        }
        Context app = ctx.getApplicationContext();
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastError = "permesso microfono mancante";
            DebugLogger.event("AUTO_VOL", "ERR no RECORD_AUDIO");
            return;
        }
        prefsCtx = app;
        UsbMicTest.stop();
        lastError = "";
        rawRms = 0;
        midRms = 0;
        devName = "-";
        paused = false;
        hasRatio = false;
        smoothRatio = refRatio;
        currentMult = 1.0f;

        AudioRecord r = openInternalMic(app, 0);
        if (r == null) {
            if (lastError.isEmpty()) lastError = "AudioRecord non inizializzato";
            DebugLogger.event("AUTO_VOL", "ERR " + lastError);
            return;
        }
        int chosenSr = openedSr;
        try {
            r.startRecording();
        } catch (Exception e) {
            lastError = "startRecording: " + e.getMessage();
        }
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            if (lastError.isEmpty()) lastError = "microfono occupato";
            r.release();
            DebugLogger.event("AUTO_VOL", "ERR " + lastError);
            return;
        }
        rec = r;
        active = true;
        final AudioRecord fr = r;
        final int fsr = chosenSr;
        DebugLogger.event("AUTO_VOL", "START sr=" + fsr + " dev=" + devName
                + " vol=" + (enabled ? 1 : 0) + " sync=" + (MicSync.isActiveForState() ? 1 : 0)
                + " ref=" + String.format(Locale.US, "%.3f", refRatio));
        th = new Thread(() -> loop(fr, fsr), "AutoVol");
        th.setDaemon(true);
        th.start();
    }

    /** 1.61: sample rate dell'ultimo AudioRecord aperto da openInternalMic(). */
    private static int openedSr = 16000;

    /**
     * 1.61: percorso di creazione del microfono interno invariato dalla 1.51/1.60 (solo BUILTIN_MIC,
     * UNPROCESSED poi MIC, 16 kHz poi 48 kHz), estratto da start() per poterlo riusare nel riavvio
     * dopo silenziamento. srOnly > 0 = solo quel sample rate (riavvio). Restituisce il record
     * inizializzato ma NON ancora avviato, oppure null.
     */
    private static AudioRecord openInternalMic(Context app, int srOnly) {
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        AudioDeviceInfo target = null;
        // 1.51: solo microfono interno del telefono (mai USB-C / cuffie / Bluetooth).
        try {
            AudioDeviceInfo[] ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            int bestScore = -1;
            for (AudioDeviceInfo d : ins) {
                if (d.getType() != AudioDeviceInfo.TYPE_BUILTIN_MIC) continue;
                String a = "";
                try { if (d.getAddress() != null) a = d.getAddress().toLowerCase(Locale.ROOT); } catch (Exception ignored) {}
                int sc = (a.contains("bottom") || a.contains("primary") || a.contains("main")) ? 2 : (a.isEmpty() ? 1 : 0);
                if (sc > bestScore) { bestScore = sc; target = d; }
            }
        } catch (Exception e) {
            lastError = "getDevices: " + e.getMessage();
        }

        int[] rates = (srOnly > 0) ? new int[]{srOnly} : new int[]{16000, 48000};
        int[] srcs = {MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC};
        AudioRecord r = null;
        int chosenSr = 16000;
        outer:
        for (int sr : rates) {
            int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) continue;
            int buf = Math.max(min, (sr / 10) * 2) * 2;
            for (int s : srcs) {
                try {
                    AudioRecord cand = new AudioRecord(s, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf);
                    if (cand.getState() == AudioRecord.STATE_INITIALIZED) {
                        r = cand;
                        chosenSr = sr;
                        break outer;
                    }
                    cand.release();
                } catch (Exception e) {
                    lastError = "AudioRecord: " + e.getMessage();
                }
            }
        }
        if (r == null) {
            if (lastError.isEmpty()) lastError = "AudioRecord non inizializzato";
            DebugLogger.event("AUTO_VOL", "ERR " + lastError);
            return null;
        }
        if (target != null) {
            try { r.setPreferredDevice(target); } catch (Exception ignored) {}
            String addr = "";
            try { addr = String.valueOf(target.getAddress()); } catch (Exception ignored) {}
            devName = "BUILTIN_MIC id=" + target.getId() + (addr.isEmpty() ? "" : " addr=" + addr);
        } else {
            devName = "mic predefinito (nessun BUILTIN_MIC elencato)";
        }
        openedSr = chosenSr;
        return r;
    }

    private static void loop(AudioRecord r, int sr) {
        AudioRecord cur = r;   // 1.61: sostituito in caso di riavvio mic

        // 1.44: blocchi da 20 ms (320 @ 16 kHz, 960 @ 48 kHz) per timestamp precisi per MicSync;
        // AutoVol continua a calcolare il rapporto ogni 100 ms (5 blocchi) come in 1.43.
        final int samplesPerMs = sr / 1000;
        final int chunkMs = 100;   // 1.45: letture da 100 ms come 1.43 (anti-blocco HAL USB-C)
        final int frameLen = samplesPerMs * chunkMs;
        short[] b = new short[frameLen];
        float[] msRms = new float[chunkMs + 4];

        // 1st-order high-pass >500 Hz (0.835 @ 16kHz, 0.938 @ 48kHz)
        final float rc = 1.0f / (2.0f * (float) Math.PI * 505.0f);
        final float dt = 1.0f / sr;
        final float hpA = rc / (rc + dt);

        float px = 0f, py = 0f;
        float r0 = 0f, r1 = 0f, r2 = 0f;
        int rIdx = 0;
        boolean rPrimed = false;
        long lastLog = 0;
        long zeroSinceMs = 0;          // 1.61
        float multAtSilence = 1.0f;    // 1.61
        long lastReopenMs = 0;         // 1.61
        int reopenAttempts = 0;        // 1.61
        boolean awaitingRecovery = false; // 1.61

        double accRawSq = 0, accMidSq = 0;
        int accN = 0;
        final int volWindow = sr / 10; // 100 ms

        while (active) {
            if (cur == null) {
                // 1.61: riapertura precedente fallita, riprova con rate limit
                try { Thread.sleep(200); } catch (InterruptedException ie) { break; }
                if (!active) break;
                long rNow = SystemClock.elapsedRealtime();
                if (!Live.running || !needsMic()) continue;
                if (lastReopenMs != 0 && (rNow - lastReopenMs) < REOPEN_MIN_GAP_MS) continue;
                lastReopenMs = rNow;
                reopenAttempts++;
                DebugLogger.event("AUTO_VOL", "MIC_SILENCED_REOPEN zero_ms=" + SILENCE_REOPEN_MS + " attempt=" + reopenAttempts + " retry_open");
                AudioRecord nr = reopenMic(null, sr);
                if (nr == null) { if (!active) break; continue; }
                cur = nr;
                awaitingRecovery = true;
                zeroSinceMs = 0;
                accRawSq = 0; accMidSq = 0; accN = 0;
                continue;
            }
            int n;
            try {
                n = cur.read(b, 0, b.length);
            } catch (Exception e) {
                lastError = "read: " + e.getMessage();
                break;
            }
            if (n < 0) {
                lastError = "read errore " + n;
                try { Thread.sleep(100); } catch (InterruptedException ie) { break; }
                continue;
            }
            if (n == 0) continue;

            long readEndMs = SystemClock.elapsedRealtime();

            // 1.61: durata di PCM esattamente a zero (microfono silenziato da Android)
            boolean allZero = true;
            for (int i = 0; i < n; i++) {
                if (b[i] != 0) { allZero = false; break; }
            }
            long zNow = readEndMs;
            if (allZero) {
                if (zeroSinceMs == 0) {
                    // inizio = fine lettura meno durata del blocco appena letto
                    zeroSinceMs = Math.max(1L, zNow - (long) n * 1000L / sr);
                    multAtSilence = currentMult;
                }
            } else {
                zeroSinceMs = 0;
                if (micSilenced) {
                    micSilenced = false;
                    DebugLogger.event("AUTO_VOL", "MIC_UNSILENCED");
                }
                if (awaitingRecovery) {
                    awaitingRecovery = false;
                    reopenAttempts = 0;
                    DebugLogger.event("AUTO_VOL", "MIC_RECOVERED");
                }
            }
            boolean silencedNow = zeroSinceMs != 0 && (zNow - zeroSinceMs) >= SILENCE_FREEZE_MS;
            if (silencedNow && !micSilenced) {
                micSilenced = true;
                // tieni l'ultimo moltiplicatore valido (o 1.00 se non ancora stabilito / gia' sceso a 0)
                if (!(currentMult > 0.0f)) currentMult = (multAtSilence > 0.0f) ? multAtSilence : 1.0f;
                else if (multAtSilence > currentMult) currentMult = multAtSilence;
            }
            if (zeroSinceMs != 0 && (zNow - zeroSinceMs) >= SILENCE_REOPEN_MS
                    && Live.running && needsMic()
                    && (lastReopenMs == 0 || (zNow - lastReopenMs) >= REOPEN_MIN_GAP_MS)) {
                lastReopenMs = zNow;
                reopenAttempts++;
                DebugLogger.event("AUTO_VOL", "MIC_SILENCED_REOPEN zero_ms=" + (zNow - zeroSinceMs) + " attempt=" + reopenAttempts);
                AudioRecord nr = reopenMic(cur, sr);
                zeroSinceMs = 0;
                accRawSq = 0; accMidSq = 0; accN = 0;
                if (nr == null) {
                    if (!active) break;          // stop()/MIC_GATE durante il riavvio
                    cur = null;                  // riapertura fallita: riprova dopo il rate limit
                    // resta "silenced": mult congelato finche' non torna un mic vivo
                    zeroSinceMs = SystemClock.elapsedRealtime() - SILENCE_FREEZE_MS;
                    continue;
                }
                cur = nr;
                awaitingRecovery = true;
                continue;
            }
            if (cur == null) continue;
            boolean wantSync = MicSync.isActiveForState();
            int msCount = 0;
            double msSq = 0;
            int msSampleN = 0;

            for (int i = 0; i < n; i++) {
                float x = b[i];
                float y = hpA * (py + x - px);
                px = x;
                py = y;
                accRawSq += x * x;
                accMidSq += y * y;
                accN++;
                if (wantSync) {
                    msSq += y * y;
                    msSampleN++;
                    if (msSampleN >= samplesPerMs) {
                        if (msCount < msRms.length) {
                            msRms[msCount++] = (float) Math.sqrt(msSq / msSampleN);
                        }
                        msSq = 0;
                        msSampleN = 0;
                    }
                }
            }

            if (wantSync && msCount > 0) {
                MicSync.pushMicChunk(msRms, msCount, readEndMs);
            }

            if (accN < volWindow) continue;

            int curRaw = (int) Math.sqrt(accRawSq / accN);
            int curMid = (int) Math.sqrt(accMidSq / accN);
            accRawSq = 0;
            accMidSq = 0;
            accN = 0;
            rawRms = curRaw;
            midRms = curMid;

            try {
                AudioDeviceInfo d = cur.getRoutedDevice();
                if (d != null && d.getProductName() != null) {
                    devName = d.getProductName().toString();
                }
            } catch (Exception ignored) {}

            if (!enabled) continue;

            if (micSilenced) {
                // 1.61: mic silenziato (zeri esatti >= 1 s): non aggiornare rapporto/mult, sub resta all'ultimo valore valido
                long sNow = System.currentTimeMillis();
                if (sNow - lastLog >= 1000) {
                    lastLog = sNow;
                    DebugLogger.event("AUTO_VOL", String.format(Locale.US,
                            "dev=%s raw=%d mid=%d in=%d r=%.3f ref=%.3f mult=%.2f silenced",
                            devName, curRaw, curMid, Live.inRms, smoothRatio, refRatio, currentMult));
                }
                continue;
            }

            int in = Live.inRms;
            if (in < 250) {
                paused = true;
            } else {
                paused = false;
                float inst = curMid / (float) Math.max(1, in);
                if (!rPrimed) {
                    r0 = r1 = r2 = inst;
                    rPrimed = true;
                } else {
                    if (rIdx == 0) r0 = inst;
                    else if (rIdx == 1) r1 = inst;
                    else r2 = inst;
                    rIdx = (rIdx + 1) % 3;
                }
                float med = median3(r0, r1, r2);
                if (!hasRatio) {
                    smoothRatio = med;
                    hasRatio = true;
                } else {
                    float aR = (med < smoothRatio) ? 0.35f : 0.18f;
                    smoothRatio += aR * (med - smoothRatio);
                }

                if (!calibrated) {
                    // 1.57: apprendimento automatico del 100% (sub fermo a x1.00 nel frattempo)
                    currentMult = 1.0f;
                    if (smoothRatio >= MIN_REF) {
                        autoCalSum += smoothRatio;
                        autoCalCount++;
                        if (autoCalCount >= AUTO_CAL_FRAMES) {
                            float avg = clamp((float) (autoCalSum / autoCalCount), MIN_REF, MAX_REF);
                            refRatio = avg;
                            calibrated = true;
                            currentMult = 1.0f;
                            Context pc = prefsCtx;
                            if (pc != null) {
                                Prefs.raw(pc).edit().putFloat(KEY_REF, refRatio).putBoolean(KEY_CALIBRATED, true).apply();
                            }
                            DebugLogger.event("AUTO_VOL", String.format(Locale.US, "AUTO_CALIB ref=%.3f n=%d", refRatio, autoCalCount));
                            autoCalSum = 0;
                            autoCalCount = 0;
                        }
                    }
                } else {
                float ref = refRatio;
                float norm = smoothRatio / Math.max(MIN_REF, ref);
                float target = (norm < 0.15f) ? 0.0f : clamp(norm, 0.0f, MAX_MULT);
                float aM = (target < currentMult) ? 0.35f : 0.20f;
                float nextM = currentMult + aM * (target - currentMult);
                if (target == 0.0f && nextM < 0.01f) nextM = 0.0f;
                currentMult = clamp(nextM, 0.0f, MAX_MULT);
                }
            }

            long now = System.currentTimeMillis();
            if (now - lastLog >= 1000) {
                lastLog = now;
                DebugLogger.event("AUTO_VOL", String.format(Locale.US,
                        "dev=%s raw=%d mid=%d in=%d r=%.3f ref=%.3f mult=%.2f%s",
                        devName, curRaw, curMid, in, smoothRatio, refRatio, currentMult,
                        paused ? " paused" : ""));
            }
        }
    }

    /**
     * 1.61: chiude e riapre il microfono interno (stesso percorso e stesso sample rate di start()).
     * Chiamato solo dal thread AutoVol. Sincronizzato con stop(): se stop()/MIC_GATE interviene,
     * il nuovo record viene chiuso e rilasciato senza perdite.
     */
    private static AudioRecord reopenMic(AudioRecord old, int sr) {
        synchronized (AutoVol.class) {
            if (old != null) {
                try { old.stop(); } catch (Throwable ignored) {}
                try { old.release(); } catch (Throwable ignored) {}
            }
            if (rec == old) rec = null;
        }
        try { Thread.sleep(180); } catch (InterruptedException ie) { return null; }
        synchronized (AutoVol.class) {
            if (!active) return null;
            Context app = prefsCtx;
            if (app == null) return null;
            AudioRecord nr = openInternalMic(app, sr);
            if (nr == null) {
                DebugLogger.event("AUTO_VOL", "MIC_REOPEN_FAIL " + lastError);
                return null;
            }
            try { nr.startRecording(); } catch (Exception e) { lastError = "startRecording: " + e.getMessage(); }
            if (nr.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                try { nr.release(); } catch (Throwable ignored) {}
                DebugLogger.event("AUTO_VOL", "MIC_REOPEN_FAIL microfono occupato");
                return null;
            }
            if (!active) {
                try { nr.stop(); } catch (Throwable ignored) {}
                try { nr.release(); } catch (Throwable ignored) {}
                return null;
            }
            rec = nr;
            DebugLogger.event("AUTO_VOL", "MIC_REOPEN_OK sr=" + openedSr + " dev=" + devName);
            return nr;
        }
    }

    static synchronized void stop() {
        if (!active && rec == null && th == null) return;
        active = false;
        AudioRecord r = rec;
        rec = null;
        // 1.45: stop() PRIMA di tutto per sbloccare subito una read() pendente
        if (r != null) { try { r.stop(); } catch (Throwable ignored) {} }
        Thread t = th;
        th = null;
        if (t != null) { try { t.join(400); } catch (InterruptedException ignored) {} }
        // 1.61: se il thread ha riaperto il mic durante il join, chiudi anche il nuovo record
        AudioRecord r2 = rec;
        rec = null;
        if (r2 != null && r2 != r) {
            try { r2.stop(); } catch (Throwable ignored) {}
            if (t != null) { try { t.join(400); } catch (InterruptedException ignored) {} }
            try { r2.release(); } catch (Throwable ignored) {}
        }
        if (r != null) {
            try { r.release(); } catch (Throwable ignored) {}
            DebugLogger.event("AUTO_VOL", "STOP");
        }
        paused = false;
        micSilenced = false;
        rawRms = 0;
        midRms = 0;
        currentMult = 1.0f;
    }
}
