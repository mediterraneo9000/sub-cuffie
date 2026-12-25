package com.alessandro.subcuffie;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;

/**
 * Captures the media mix (MediaProjection, or the shell-uid engine for Spotify) and plays copies:
 *  - "sub" copy  -> headphone output (jack 3,5 mm or USB-C), delayed by max(0, delay);
 *  - "auto" copy -> Bluetooth A2DP, only when the original ended up on the headphones while the car is
 *                   still an audio output (then the original is turned down to the minimum), delayed by max(0, -delay).
 * 1.8: plugging a wired/USB headset makes Bluetooth drop the car as active A2DP device (it vanishes from the outputs).
 * The engine (shell uid) makes it active again (ROUTE_CAR) and, if needed, prefers it for media (PREFER_BT):
 * the original goes back to the car and the sub copy, explicitly routed, stays on the headphones.
 * When the original already plays on Bluetooth, the car is never touched (no copy there = no echo).
 * 1.11: the app no longer moves the original back to the car (PREFER_BT / MediaRouter) while the car is an output:
 * that back-and-forth chopped the audio between headphones and car. With headphones + car output, the sub copy uses
 * the alarm stream (not a MEDIA track explicitly routed to the headphones); if the original lands on the headphones,
 * state 2 lowers it and the app sends its own copy to the car.
 */
public class SubService extends Service {
    static final String ACTION_STOP = "com.alessandro.subcuffie.STOP";

    private MediaProjection projection;
    private Thread thread;
    private volatile boolean running;
    private boolean stopping;
    private boolean sysMode;
    private volatile Socket sysSocket;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AudioManager am;
    private int savedMusicIdx = -1;
    private int savedAlarmIdx = -1;   // 1.39: STREAM_ALARM salvato prima di alzarlo al max in Android Auto (st == 8)
    // 1.8 routing through the shell engine
    private volatile boolean routeBusy, prefSet;
    private volatile long engineDownUntil;
    private long lastRouteTry, btSince;
    private int routeTries;
    private long rmsSum = 0, rmsN = 0, rmsT0 = 0;   // 1.36
    private boolean prefTried;
    // 1.11: the car stays an output -> reset the ROUTE_CAR tries only after 20 s; count where the original jumps
    private long btStableSince;
    private int lastOrigKind;
    // 1.13: "HQ" = engine loopback-only capture at 48 kHz stereo. The original is diverted (not played), the app
    // replays it to the Bluetooth speaker (delayed) and to the headphones. 1.14: used at every delay while both outputs are present.
    private volatile long hqBlockUntil;
    static final int WIFI_CAR_MAX_MS = 7000;   // 1.22: max delay of the car copy in Wi-Fi mode (5 s buffer + 2000 ms)
    static final int HQ_CAP_EST_MS = 40;

    // 1.25: lock of the car (Bluetooth) output latency in Wi-Fi mode. The car copy had no latency control: its
    // latency ("Buffer uscita: auto") drifted from 354 ms to 1090 ms while the Mate 10 stayed on its timestamps.
    private final int[] lockVals = new int[10];
    private int lockN;
    private long lockSinceMs;
    private int targetCarOutMs = -1;
    private double smoothCarOut = -1;
    private double carIntMs;
    private int carRateSet = 48000;
    private boolean carRateOk = true;
    private int carTargetInit;
    private boolean carSkipPending;
    private long carTrimCounter;

    private void resetCarLock() {
        lockN = 0;
        lockSinceMs = 0;
        targetCarOutMs = -1;
        smoothCarOut = -1;
        carIntMs = 0;
        carRateSet = 48000;
        carRateOk = true;
        carSkipPending = false;
        carTrimCounter = 0;
        Live.carSync = "";
    }

    /** Called about every 500 ms with the measured car output latency. */
    private void carLockUpdate(AudioTrack tr, int meas, int rate, long now, boolean active) {
        if (!active || tr == null || meas < 0) {
            if (tr == null) Live.carSync = "";
            return;
        }
        if (targetCarOutMs < 0) {
            if (lockN == 0) lockSinceMs = now;
            if (lockN < lockVals.length) lockVals[lockN] = meas;
            lockN++;
            if (lockN >= lockVals.length && now - lockSinceMs >= 2000) {
                int[] v = lockVals.clone();
                java.util.Arrays.sort(v);
                int med = (v[4] + v[5]) / 2;
                targetCarOutMs = Math.max(60, Math.min(1500, med));
                smoothCarOut = meas;
                carIntMs = 0;
            } else {
                Live.carSync = "Auto sync: misura latenza auto (" + Math.min(lockN, lockVals.length) + "/10)";
                return;
            }
        }
        smoothCarOut += 0.15 * (meas - smoothCarOut);
        double err = smoothCarOut - targetCarOutMs;          // > 0: car output late
        double e = Math.abs(err) < 3 ? 0 : err;
        double limit = Math.abs(err) > 100 ? 384 : Math.abs(err) < 50 ? 144 : 288;   // 0.8% / 0.3% / 0.6%
        if (carRateOk) {
            carIntMs += e * 0.5 * 0.1;                        // integral, Hz
            if (carIntMs > 150) carIntMs = 150;
            if (carIntMs < -150) carIntMs = -150;
            double d = e * 2.0 + carIntMs;                    // late -> faster
            if (d > limit) d = limit;
            if (d < -limit) d = -limit;
            if (e == 0 && Math.abs(carIntMs) < 1) d = 0;
            int want = (int) Math.round(rate + d);
            if (Math.abs(want - carRateSet) >= 2 || (d == 0 && carRateSet != rate)) {
                int rc;
                try { rc = tr.setPlaybackRate(want); } catch (Throwable t) { rc = -99; }
                if (rc != AudioTrack.SUCCESS) {
                    carRateOk = false;
                    try { tr.setPlaybackRate(rate); } catch (Throwable ignored) {}
                    carRateSet = rate;
                } else carRateSet = want;
            }
        }
        if (!carRateOk && smoothCarOut > targetCarOutMs + 250) carSkipPending = true;
        Live.carSync = "Auto sync: target " + targetCarOutMs + " ms · err " + String.format(java.util.Locale.ITALY, "%+.0f", err)
                + " ms · rate " + carRateSet + " Hz" + (carRateOk ? "" : " (velocità non regolabile: correzione a campioni)");
    }

    // 1.26: wired (USB-C / jack) HQ feedforward sync. Measures diff = carOut - subOut every 500 ms, locks its median
    // after 10 valid readings (>= 2 s), and shifts the effective delay by the smoothed difference, so a jump of the
    // Bluetooth (or USB-C) output buffer is cancelled in the delay lines. No feedback: the delay lines do not change
    // the output buffers being measured.
    private final int[] wdVals = new int[10];
    private int wdN;
    private long wdSinceMs;
    private volatile int wdTarget = Integer.MIN_VALUE;
    private volatile double wdSmooth;
    private volatile boolean wdHasSmooth;
    private volatile boolean wdFromSaved;
    private volatile int compTarget;   // wanted compensation (ms), updated on the 500 ms tick
    private volatile int compCur;      // applied compensation (ms), slewed on every chunk
    static final int COMP_MAX_MS = 500;   // 1.55: raised from 150 ms so BT HQ buffer shifts never saturate

    private void resetWiredSync() {
        wdN = 0;
        wdSinceMs = 0;
        int saved = Live.calibratedDiffMs;
        if (saved != Integer.MIN_VALUE) {
            wdTarget = saved;
            wdFromSaved = true;
        } else {
            wdTarget = Integer.MIN_VALUE;
            wdFromSaved = false;
        }
        wdHasSmooth = false;
        wdSmooth = 0;
        compTarget = 0;
        compCur = 0;
    }

    private void applyCalibrationResult(int newDelayMs, int snapCarOut, int snapSubOut, boolean wiredHq) {
        Live.delayMs = newDelayMs;
        Live.delayDirty = false;
        compCur = 0;
        compTarget = 0;
        if (wiredHq && snapCarOut >= 0 && snapSubOut >= 0) {
            int diff = snapCarOut - snapSubOut;
            Live.calibratedDiffMs = diff;
            wdTarget = diff;
            wdSmooth = diff;
            wdHasSmooth = true;
            wdFromSaved = true;
        } else if (wiredHq) {
            Live.calibratedDiffMs = Integer.MIN_VALUE;
            resetWiredSync();
        }
        Prefs.save(this);
    }

    private void wiredSyncUpdate(long now, boolean active, int so, boolean soLost, int co) {
        if (!active) return;
        if (so < 0 || co < 0 || soLost) return;
        int diff = co - so;
        if (wdTarget == Integer.MIN_VALUE) {
            if (wdN == 0) wdSinceMs = now;
            if (wdN < wdVals.length) wdVals[wdN] = diff;
            wdN++;
            if (wdN >= wdVals.length && now - wdSinceMs >= 2000) {
                int[] v = wdVals.clone();
                java.util.Arrays.sort(v);
                wdTarget = (v[4] + v[5]) / 2;
                wdSmooth = diff;
                wdHasSmooth = true;
                wdFromSaved = false;
            } else {
                Live.carSync = "Sync cavo: misura differenza latenze (" + Math.min(wdN, wdVals.length) + "/10)";
                return;
            }
        } else {
            if (!wdHasSmooth) { wdSmooth = diff; wdHasSmooth = true; }
            else wdSmooth += 0.2 * (diff - wdSmooth);
        }
        // 1.27: after manual delay edit settles for 3 s, persist wdTarget so restarts keep alignment
        if (Live.delayDirty && now - Live.delayChangedMs >= 3000) {
            Live.delayDirty = false;
            if (wdTarget != Integer.MIN_VALUE) {
                Live.calibratedDiffMs = wdTarget;
                wdFromSaved = true;
                Prefs.save(this);
            }
        }
        double err = wdSmooth - wdTarget;          // > 0: car output late compared with the sub
        if (Math.abs(err) >= 3) {                  // deadband: keep the previous compensation inside +/-3 ms
            compTarget = (int) Math.max(-COMP_MAX_MS, Math.min(COMP_MAX_MS, Math.round(err)));   // 1.33
        }
        Live.carSync = "Sync cavo: diff target " + wdTarget + " ms" + (wdFromSaved ? " (salvato)" : "")
                + " · ora " + Math.round(wdSmooth) + " ms · comp "
                + String.format(java.util.Locale.ITALY, "%+d", compCur) + " ms";
    }

    /** Fallback when setPlaybackRate is not supported: drop/duplicate single frames (and 5 ms if runaway). */
    private int carTrim(short[] b, int len, int rate) {
        if (carRateOk || targetCarOutMs < 0 || smoothCarOut < 0) return len;
        int frames = len / 2;
        if (carSkipPending) {
            carSkipPending = false;
            int skip = Math.min(frames / 2, rate * 5 / 1000);
            if (skip > 0) {
                System.arraycopy(b, skip * 2, b, 0, (frames - skip) * 2);
                return (frames - skip) * 2;
            }
        }
        double err = smoothCarOut - targetCarOutMs;
        if (Math.abs(err) <= 15) return len;
        carTrimCounter += frames;
        if (carTrimCounter < 200) return len;
        carTrimCounter -= 200;
        if (err > 0) {                       // late: drop one frame
            if (frames < 2) return len;
            System.arraycopy(b, 2, b, 0, (frames - 1) * 2);
            return (frames - 1) * 2;
        }
        if ((frames + 1) * 2 <= b.length) {  // early: duplicate the first frame
            // src/dst overlap: copy downwards is safe only if done backwards
            for (int i = frames - 1; i >= 0; i--) { b[(i + 1) * 2] = b[i * 2]; b[(i + 1) * 2 + 1] = b[i * 2 + 1]; }
            return (frames + 1) * 2;
        }
        return len;
    }   // estimated capture path latency (submix + 10 ms reads + socket)

    private boolean hqWanted(long now, AudioDeviceInfo phones, AudioDeviceInfo bt) {
        // 1.19: Wi-Fi (Mate 10) counts as the sub output: no headphones needed on this phone.
        boolean subOutPresent = phones != null || Live.subOut == 3;
        return sysMode && subOutPresent && bt != null && now >= hqBlockUntil;   // 1.14: anche a -1000 e sopra, altrimenti tornando all'originale la cassa salta avanti di circa 1 s
    }

    /** Sends one routing request to the engine off the audio thread. */
    private void engineAsync(final String cmd, final String arg) {
        routeBusy = true;
        new Thread(() -> {
            try {
                String r = EngineClient.request(getApplicationContext(), cmd, arg, 8000);
                if (r == null) {
                    engineDownUntil = SystemClock.elapsedRealtime() + 15000;
                    r = "motore non attivo: sorgente «Sistema» › «Avvia motore» (oppure scegli l'auto a mano)";
                } else if (r.startsWith("ERR vecchio")) {
                    engineDownUntil = SystemClock.elapsedRealtime() + 60000;
                }
                if ("PREFER_BT".equals(cmd) && r.startsWith("OK")) prefSet = true;
                Live.engineRoute = ("ROUTE_CAR".equals(cmd) ? "Riattiva auto: " : "Musica preferita sull'auto: ") + r;
                Live.routeMsg = Live.engineRoute;
            } catch (Throwable t) {
                Live.engineRoute = cmd + ": " + t;
            } finally {
                routeBusy = false;
            }
        }, "route").start();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        Prefs.load(this);
        Notif.channel(this);
        am = getSystemService(AudioManager.class);
        Live.carName = Prefs.raw(this).getString("carName", "");
        DebugLogger.init(this);   // 1.34
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        sysMode = intent.getBooleanExtra("system", false);
        startForeground(Notif.ID_RUN, Notif.running(this), sysMode
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        if (running) return START_NOT_STICKY;
        Live.lastError = "";
        if (!sysMode) {
            int code = intent.getIntExtra("code", 0);
            Intent data = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra("data", Intent.class) : intent.getParcelableExtra("data");
            try {
                MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
                projection = data == null ? null : mpm.getMediaProjection(code, data);
            } catch (Exception e) {
                Live.lastError = "MediaProjection: " + e;
                projection = null;
            }
            if (projection == null) {
                if (Live.lastError.isEmpty()) Live.lastError = "Permesso di cattura non valido";
                shutdown();
                return START_NOT_STICKY;
            }
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { shutdown(); }
            }, main);
        }
        running = true;
        Live.startedMs = SystemClock.elapsedRealtime();
        AutoVol.outputReady = false;   // 1.45: mic aperto solo ~1.5 s dopo che subTr suona (vedi micGateTick)
        micArmed = false;
        DebugLogger.event("START", (sysMode ? "sorgente sistema" : "sorgente MediaProjection") + " | " + Routes.listOutputsFull(am)
                + " | AA: " + Routes.aaDetect(this, am) + (Live.forceAa ? " forzata" : ""));   // 1.34
        thread = new Thread(this::loop, "sub-capture");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        return START_NOT_STICKY;
    }

    private void loop() {
        // 1.26: real-time audio priority, so MIUI cannot park the capture/playback thread when Telegram or the launcher animates
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        Live.sysRunning = sysMode;
        try {
            AudioPlaybackCaptureConfiguration cfg = null;
            if (!sysMode) {
                cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
            }
            int fails = 0;
            while (running) {
                int r = session(cfg);
                if (r == 0) break;
                if (r == 3) { fails = 0; continue; }   // 1.13: capture mode change (normal <-> HQ), restart at once
                if (++fails > 5) { Live.lastError = "Motore di sistema non raggiungibile: premi «Avvia motore»."; break; }
                SystemClock.sleep(1000);
            }
        } catch (Throwable e) {
            Live.lastError = "Cattura: " + e;
        } finally {
            Live.running = false;
            Live.sysRunning = false;
            Live.wifiActive = false;
            WifiLink.svcWant(false);
            Live.level = 0f;
            restoreOriginal();
            restoreAlarmForAA();
        }
        if (running) main.post(this::shutdown);
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(b, off, len);
            if (n < 0) throw new IOException("motore disconnesso");
            off += n;
            len -= n;
        }
    }

    /** Discards exactly `bytes` bytes. Unlike skip(), a short read cannot leave the PCM stream on an odd byte. */
    private static void discardFully(InputStream in, long bytes) throws IOException {
        byte[] tmp = new byte[2048];
        while (bytes > 0) {
            int n = in.read(tmp, 0, (int) Math.min(tmp.length, bytes));
            if (n < 0) throw new IOException("motore disconnesso");
            bytes -= n;
        }
    }

    /** Writes every sample. A non-blocking write can return early and the missing tail is a click. */
    private static int writeAll(AudioTrack t, short[] b, int len) {
        int off = 0;
        while (off < len) {
            int w = t.write(b, off, len - off);
            if (w < 0) return w;
            if (w == 0) break;
            off += w;
        }
        return off;
    }

    /** 1.34: copies raw counters into Live for the CSV log (500 ms tick only, no I/O). */
    private void publishTelemetry(AudioTrack subTr, AudioTrack carTr, long subWritten, long carWritten, AudioTimestamp ts) {
        try {
            Live.compMs = compCur;
            Live.subWrittenFrames = subWritten; Live.carWrittenFrames = carWritten;
            if (subTr != null && subTr.getTimestamp(ts)) { Live.subTsFrames = ts.framePosition; Live.subTsNs = ts.nanoTime; }
            else { Live.subTsFrames = -1; Live.subTsNs = -1; }
            if (carTr != null && carTr.getTimestamp(ts)) { Live.carTsFrames = ts.framePosition; Live.carTsNs = ts.nanoTime; }
            else { Live.carTsFrames = -1; Live.carTsNs = -1; }
            Live.carUnderruns = carTr != null ? carTr.getUnderrunCount() : 0;
        } catch (Throwable ignored) {}
    }

    private static void release(AudioTrack t) {
        if (t != null) try { t.release(); } catch (Exception ignored) {}
    }

    /** Output latency estimate in ms (frames written but not yet played), -1 if unknown. */
    private static int outMs(AudioTrack t, long written, int rate, AudioTimestamp ts) {
        if (t == null) return -1;
        try {
            if (t.getTimestamp(ts) && ts.framePosition > 0) {
                double pend = (written - ts.framePosition) * 1000.0 / rate;
                double since = (System.nanoTime() - ts.nanoTime) / 1e6;
                // 1.33: ignore stale / future timestamps
                if (since <= 2000.0 && since >= -500.0) return (int) Math.max(0, Math.round(pend - since));
            }
            int l = Audio.hiddenLatency(t);
            if (l >= 0) return l;
            return (int) Math.max(0, (written - (t.getPlaybackHeadPosition() & 0xffffffffL)) * 1000 / rate);
        } catch (Exception e) {
            return -1;
        }
    }

    /** Turns Spotify's original down to the minimum on the headphones (state 2), remembering the old level. */
    private void lowerOriginal() {
        if (Live.origLowered) return;
        try {
            savedMusicIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int min = Math.max(1, am.getStreamMinVolume(AudioManager.STREAM_MUSIC)); // 0 would mute the whole stream (also the car copy)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, min, 0);
            Live.origLowered = true;
        } catch (Exception e) {
            Live.note = "Non riesco ad abbassare l'originale: " + e.getMessage();
        }
    }

    /** Restores the headphone music level, only while music is still routed to the headphones. */
    private void restoreOriginal() {
        if (!Live.origLowered) return;
        restoreSavedMusicVolume();
        Live.origLowered = false;
    }

    /** Puts back the music volume saved before the app lowered the original, if it is still at the minimum. */
    private void restoreSavedMusicVolume() {
        if (savedMusicIdx < 0) return;
        try {
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int min = Math.max(1, am.getStreamMinVolume(AudioManager.STREAM_MUSIC));
            if (cur <= min && savedMusicIdx > cur)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicIdx, 0);
        } catch (Exception ignored) {}
    }

    /** 1.39: in Android Auto (st == 8) subTr usa USAGE_ALARM; alza STREAM_ALARM al massimo (senza toccare STREAM_MUSIC) così MasterVol 0..100% ha piena dinamica. */
    private void boostAlarmForAA() {
        try {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            int cur = am.getStreamVolume(AudioManager.STREAM_ALARM);
            if (savedAlarmIdx < 0) savedAlarmIdx = cur;
            if (cur < max) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0);
                DebugLogger.event("AA_ALARM_VOL", "STREAM_ALARM " + cur + " -> " + max + "/" + max);
            }
        } catch (Exception ignored) {}
    }

    /** 1.39: ripristina STREAM_ALARM al livello precedente quando si esce da st == 8 o si ferma il servizio. */
    private void restoreAlarmForAA() {
        if (savedAlarmIdx < 0) return;
        int prev = savedAlarmIdx;
        savedAlarmIdx = -1;
        try {
            am.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0);
            DebugLogger.event("AA_ALARM_VOL", "STREAM_ALARM ripristinato a " + prev);
        } catch (Exception ignored) {}
    }

    /** @return 0 stop, 2 engine lost (retry). */
    private int session(AudioPlaybackCaptureConfiguration cfg) {
        AudioRecord rec = null;
        AudioTrack subTr = null, carTr = null;
        long subTrBornMs = 0;   // 1.34
        Socket sock = null;
        AutoCalib.Session calib = null;
        AudioTrack calSubTr = null;          // 1.46: temporary USAGE_ALARM sub track during calibration
        long calSubWritten = 0;
        int calSubOutMs = -1;
        int subTrOutMsBefore = -1;
        final boolean sys = sysMode;
        try {
            final int rate = sys ? 48000 : Audio.nativeRate(am);
            Live.rate = rate;
            final int chunkMs = 10;
            final int chunk = rate * chunkMs / 1000 * 2;
            final int maxQueueMs = 400, keepMs = 80;
            final int maxQueue = maxQueueMs * rate / 1000 * 2;
            final int keep = keepMs * rate / 1000 * 2;
            short[] buf;
            InputStream sin = null;
            byte[] raw = null;
            short[] mono = null;
            Dsp.Upsampler3 up = null;

            boolean hqTry = false;
            if (sys) {
                long t0 = SystemClock.elapsedRealtime();
                if (hqWanted(t0, Routes.findPhones(am, Live.subOut), Routes.findBt(am))) {
                    try {
                        sock = EngineClient.openCapture(this, true);
                        hqTry = true;
                        Live.hqMsg = "";
                    } catch (IOException e) {
                        sock = null;
                        boolean old = "motore senza HQ".equals(e.getMessage());
                        hqBlockUntil = t0 + (old ? 30000 : 60000);
                        Live.hqMsg = old ? "Per ritardare la cassa serve il motore aggiornato: sorgente «Sistema» › «Avvia motore»."
                                : "Il motore non riesce a deviare l'audio originale (" + e.getMessage() + "): la cassa resta senza ritardo.";
                    }
                }
                if (sock == null) sock = EngineClient.openCapture(this);
                sysSocket = sock;
                sin = sock.getInputStream();
            }
            final boolean hq = hqTry;
            Live.hq = hq;
            final int bpms = hq ? 192 : 32;          // bytes per ms from the engine: 48 kHz stereo or 16 kHz mono
            final int frameMask = hq ? ~3 : ~1;
            final long sessionStart = SystemClock.elapsedRealtime();
            int carBadEvals = 0;
            // 1.48: USB-C / BT settle debounce, carTr stall/misroute watchdog, subTr speaker-bounce recovery
            boolean prevPhones = Routes.findPhones(am, Live.subOut) != null;
            boolean prevBt = Routes.findBt(am) != null;
            long routeSettleUntil = 0;
            long carTrBornMs = 0, lastCarRecoveryMs = 0, carHighOutSince = 0;
            int wdUrBase = 0, wdDropsBase = 0, wdStallEvals = 0;
            long wdUrWinMs = 0, wdDropsWinMs = 0, wdCarWrittenPrev = 0;
            int subBadEvals = 0;
            long lastSubRebindMs = 0;
            if (sys) {
                raw = new byte[(maxQueueMs + 20) * bpms + 64];
                mono = new short[raw.length / 2];
                buf = hq ? new short[raw.length / 2] : new short[mono.length * 6];
                up = new Dsp.Upsampler3();
            } else {
                int minRec = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                if (minRec <= 0) minRec = rate / 50 * 4;
                int recBytes = Math.max(minRec, chunk * 2 * 4);
                AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
                rec = new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(recBytes)
                        .setAudioPlaybackCaptureConfig(cfg).build();
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord non inizializzato");
                rec.startRecording();
                buf = new short[recBytes / 2 + chunk * 2];
            }
            short[] outSub = new short[buf.length], outCar = new short[buf.length];
            short[] calSubIn = new short[buf.length], calCarIn = new short[buf.length];   // 1.54: Spotify-path calibration injection
            final Dsp.CarHighPass carHp = new Dsp.CarHighPass();   // 1.55: 75 Hz Butterworth HPF on carTr in BT HQ (st=7)
            Live.running = true;
            Live.drops = 0;

            boolean wifiWas = false;
            resetCarLock();
            resetWiredSync();   // 1.26
            WifiLink.resetStream();
            int cap = rate * 2 * 36 / 10 + buf.length;     // 1.12: 3.6 s, fits the 1000 ms reserve + 2000 ms and one full chunk
            // 1.22: Wi-Fi (Mate 10): the car copy is delayed by up to 7000 ms (5 s buffer on the Mate 10 + 2000 ms) -> 8 s ring
            cap = Math.max(cap, rate * 2 * 8 + buf.length);   // 8 s ring in every mode (jack/USB-C delays unchanged, max 3000 ms)
            DelayLine dlSub = new DelayLine(cap), dlCar = new DelayLine(cap);
            int subDevId = -2, subUsageCur = -1, carDevId = -2, carUsageCur = -1;
            boolean subLL = false;   // 1.37
            int subTarget = 0, subCap = 0, subLastUr = 0, carTarget = 0, carCap = 0, carLastUr = 0;
            long lastEval = 0, lastAdapt = 0, lastLat = 0, lastForce = 0, subWritten = 0, carWritten = 0;
            boolean forceTried = false;
            routeTries = 0; lastRouteTry = 0; btSince = 0; prefTried = false; engineDownUntil = 0;
            btStableSince = 0; lastOrigKind = 0; Live.origFlips = 0; Live.subLostMs = 0;
            Live.engineRoute = ""; Live.carGets = "-";
            float follow = 1f;
            AudioTimestamp ts = new AudioTimestamp();

            while (running) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastEval > 500) {
                    lastEval = now;
                    final boolean wifi = Live.subOut == 3;   // 1.19
                    Live.wifiActive = wifi;
                    if (wifi) { WifiLink.svcWant(true); WifiLink.ensureOpen(); } else WifiLink.svcWant(false);
                    if (wifi != wifiWas) { wifiWas = wifi; release(subTr); subTr = null; subDevId = -2; dlSub.clear(); WifiLink.resetStream(); }
                    AudioDeviceInfo phones = wifi ? null : Routes.findPhones(am, Live.subOut);
                    AudioDeviceInfo bt = Routes.findBt(am);
                    // 1.36: Android Auto + sub USB-C (A2DP disattivato da Android Auto)
                    String aaWhy = Routes.aaDetect(this, am);
                    Live.aaWhy = aaWhy;
                    final boolean aa = !wifi && phones != null && bt == null && (!aaWhy.isEmpty() || Live.forceAa);
                    if (aa != Live.aaMode) DebugLogger.event("AA_MODE", (aa ? "ON " : "OFF ") + (aaWhy.isEmpty() ? (Live.forceAa ? "forzata" : "") : aaWhy));
                    Live.aaMode = aa;
                    AudioDeviceInfo orig = Routes.fromPlaybackConfigs(am);
                    String how = "letto dal sistema";
                    if (orig == null) { orig = Routes.probeDefault(rate); how = "stimato (uscita musica predefinita)"; }
                    Live.btDev = Routes.describe(bt);
                    Live.outputs = Routes.listOutputs(am);
                    Live.origDev = orig == null ? "non rilevato" : Routes.describe(orig);
                    Live.origHow = how;
                    boolean origOnPhones = orig != null && Routes.isPhones(orig.getType());
                    boolean origOnBt = orig != null && Routes.isBt(orig.getType());
                    // Not detected: with headphones in and no car among the outputs, Android plays media on the headphones.
                    if (orig == null && phones != null) { if (bt == null) origOnPhones = true; else origOnBt = true; }
                    if (bt != null) {
                        String n = String.valueOf(bt.getProductName());
                        if (!n.isEmpty() && !n.equals(Live.carName)) { Live.carName = n; Prefs.raw(this).edit().putString("carName", n).apply(); }
                    }
                    String note = "";

                    // --- 1.11: where the original is playing, and how often Android moves it ---
                    int kind = origOnPhones ? 1 : origOnBt ? 2 : 0;
                    if (kind != 0) {
                        if (lastOrigKind != 0 && kind != lastOrigKind) Live.origFlips++;
                        lastOrigKind = kind;
                    }

                    // --- bring the car back as an output with the shell engine, only when it is NOT an output ---
                    // 1.10 also asked Android to move the original back to Bluetooth (PREFER_BT, MediaRouter every 10 s)
                    // and restarted that cycle every time the original reached the car (routeTries = 0): with USB
                    // headphones in, the original went back and forth between headphones and car, and every move cut
                    // a piece of audio. 1.11 never moves the original: when it lands on the headphones while the car is
                    // an output, the original is turned down and the app sends its own copy to the car (state 2).
                    boolean engineWorking = false;
                    if (aa) {
                        btStableSince = 0;   // 1.36: Android Auto: niente riattivazione Bluetooth
                    } else if (phones != null && bt == null) {
                        btStableSince = 0;
                        if (routeBusy) engineWorking = true;
                        else if (now >= engineDownUntil && routeTries < 4) {
                            if (now - lastRouteTry > 4000) { lastRouteTry = now; routeTries++; engineAsync("ROUTE_CAR", Live.carName); }
                            engineWorking = true;
                        }
                    } else if (phones != null) {
                        if (btStableSince == 0) btStableSince = now;
                        if (now - btStableSince > 20000) routeTries = 0;
                    } else {
                        routeTries = 0; btStableSince = 0;
                    }

                    // 1.48: debounce MIUI USB-C / BT A2DP routing renegotiation before opening HQ (st=7)
                    if (!hq) {
                        if (phones == null && !wifi) {
                            routeSettleUntil = 0;
                        } else if (!aa) {
                            if (!prevPhones && phones != null && !wifi) {
                                routeSettleUntil = Math.max(routeSettleUntil, now + 1300);
                                DebugLogger.event("ROUTE_SETTLE", "USB-C collegato: attendo ~1.5 s prima di HQ");
                            }
                            if (!prevBt && bt != null) {
                                routeSettleUntil = Math.max(routeSettleUntil, now + 600);
                                DebugLogger.event("ROUTE_SETTLE", "BT riapparso: attendo ~0.7 s prima di HQ");
                            }
                        }
                    }
                    prevPhones = phones != null;
                    prevBt = bt != null;

                    final boolean settlingForHq = sys && !hq && routeSettleUntil > 0 && now < routeSettleUntil && hqWanted(now, phones, bt);
                    final boolean canSwitchHq = !settlingForHq && (routeSettleUntil > 0 || now - sessionStart > 1500);
                    // 1.13: switch capture mode (only after settle / 1.5 s, so routing renegotiation does not wedge carTr)
                    if (sys && canSwitchHq && hqWanted(now, phones, bt) != hq) return 3;
                    if (hq && ((phones == null && !wifi) || bt == null)) return 3;   // HQ needs both outputs: back to the original at once
                    int st;
                    if (hq) st = 7;                  // original diverted: the app plays both copies
                    else if (phones == null && !wifi) st = 3;
                    else if (aa) st = 8;             // 1.36: Android Auto + sub USB-C
                    else if (settlingForHq) st = 6;  // 1.48: wait for MIUI routing settle instead of creating a throwaway st=2 carTr
                    else if (origOnBt) st = 1;
                    else if (origOnPhones && bt != null && Live.appSendsCar) st = 2;
                    else if (origOnPhones && engineWorking) st = 6;
                    else if (origOnPhones) st = 4;   // original on the headphones: never add a second copy there
                    else st = 5;                     // original on the phone speaker or elsewhere, not on the car
                    // Legacy MediaRouter request, only while the car is missing from the outputs (it can make it active again).
                    if (!aa && origOnPhones && bt == null && (!forceTried || now - lastForce > 10000)) {
                        forceTried = true;
                        lastForce = now;
                        main.post(() -> { String m = Routes.forceBluetooth(SubService.this); if (Live.engineRoute.isEmpty()) Live.routeMsg = m; });
                    }
                    if (!origOnPhones || bt != null) forceTried = false;
                    if (bt == null) main.post(() -> Live.mrBt = Routes.mediaRouterBt(SubService.this));
                    else Live.mrBt = "-";
                    Live.state = st;
                    if (st == 2) lowerOriginal();          // before the sub copy: it must not double the original at full level
                    else if (st == 3 || st == 8) restoreOriginal();   // headphones unplugged: give the music its level back
                    if (st == 8) boostAlarmForAA(); else restoreAlarmForAA();   // 1.39: piena dinamica USB-C su USAGE_ALARM in AA

                    // --- sub copy ---
                    // Alarm stream when the app lowered the headphone music level (not at the minimum too), and
                    // 1.11: also whenever the car is an output. An explicitly routed MEDIA track on the headphones can
                    // drag the media strategy (YouTube's track, while it restarts) to the headphones, and every media
                    // route change invalidated it (lost buffer, stalled loop: "sub 1479 ms", "scarti").
                    int wantUsage = (Live.origLowered || bt != null) ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_MEDIA;
                    // 1.16: in HQ the jack (wired 3,5 mm) copy uses the media stream: Android lowers alarm/sonification
                    // sounds on headsets (-6 dB, and capped to the music volume, in AOSP) while music plays. USB-C unchanged.
                    if (st == 8) wantUsage = AudioAttributes.USAGE_ALARM;   // 1.36: non trascinare il media di Android Auto sulle cuffie
                    if (st == 7 && phones != null && Routes.isWired(phones.getType())) wantUsage = AudioAttributes.USAGE_MEDIA;
                    if (wifi) {
                        // 1.19: the sub copy goes over Wi-Fi to the Mate 10 Pro (Sub Ricevitore), no local headphones.
                        if (subTr != null) { release(subTr); subTr = null; }
                        subDevId = -1;
                        InetAddress wt = WifiLink.target();
                        Live.subReq = "Wi-Fi (Mate 10)";
                        Live.subRouted = wt == null ? "Mate 10 non ancora trovato" : "Mate 10 " + wt.getHostAddress() + ":" + WifiLink.targetPort()
                                + (WifiLink.manual() ? " (IP manuale)" : "");
                        Live.subMatch = wt == null ? 0 : 1;
                        // same echo protection as the headphones when the original is not diverted (not HQ)
                        Live.subMuted = !hq && (st == 4 || st == 6 || (st == 2 && !Live.origLowered));
                        if (wt == null) note = "Mate 10 non ancora trovato: apri «Sub Ricevitore» sul Mate 10 (stessa rete Wi-Fi o hotspot di questo telefono).";
                        else if (!hq) note = "Wi-Fi senza qualità piena: per il ritardo bidirezionale e i 48 kHz stereo servono la sorgente «Sistema» e l'auto/cassa Bluetooth attiva.";
                    } else if (st == 3) {
                        release(subTr); subTr = null; subDevId = -1; subBadEvals = 0;
                        Live.subReq = "nessuna cuffia collegata"; Live.subRouted = "-"; Live.subMatch = 0;
                        note = "Collega le cuffie (jack o USB-C): la copia per il sub è in pausa.";
                    } else if (settlingForHq && subTr == null) {
                        // 1.48: avoid opening a throwaway subTr during the brief USB-C/BT settle before HQ
                        Live.subReq = Routes.describe(phones); Live.subRouted = "(assestamento)"; Live.subMatch = 0;
                        Live.subMuted = true;
                        note = "Assestamento routing USB-C / Bluetooth in corso…";
                    } else {
                        final boolean wantLL = st == 8;   // 1.37: Android Auto -> sub USB-C a bassa latenza
                        if (subTr == null || phones.getId() != subDevId || wantUsage != subUsageCur || wantLL != subLL) {
                            release(subTr);
                            micPauseForOutput("SUB_RECREATE");   // 1.45
                            subTr = Routes.track(rate, wantUsage, phones, wantLL);
                            subLL = wantLL;
                            subTrBornMs = now;   // 1.34
                            subBadEvals = 0;
                            DebugLogger.event("SUB_RECREATE", Routes.describe(phones));
                            subDevId = phones.getId(); subUsageCur = wantUsage;
                            subWritten = 0; subLastUr = subTr.getUnderrunCount();
                            subCap = subTr.getBufferCapacityInFrames();
                            subTarget = wantLL ? Math.max(Math.min(subCap, rate / 40), Math.min(subCap, AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) / 4))   // 1.37: ~25 ms
                                    : Math.min(subCap, rate / 5);   // ~200 ms: small low-latency buffers crackle
                            DebugLogger.event("SUB_BUF", (wantLL ? "LL " : "normale ") + subTarget + " frame (" + (subTarget * 1000 / rate) + " ms), cap " + subCap);
                            subTr.setBufferSizeInFrames(subTarget);
                            dlSub.clear();
                            resetWiredSync();   // 1.26
                        }
                        AudioDeviceInfo rd = subTr.getRoutedDevice();
                        Live.subReq = Routes.describe(phones);
                        Live.subRouted = rd == null ? "(non ancora noto)" : Routes.describe(rd);
                        Live.subMatch = rd == null ? 0 : (Routes.isPhones(rd.getType()) ? 1 : -1);
                        // never let the sub copy land on the car / speaker, never on top of the original on the headphones
                        final boolean subWrongDev = rd != null && !Routes.isPhones(rd.getType());
                        Live.subMuted = subWrongDev || st == 4 || st == 6
                                || (st == 2 && !Live.origLowered);   // original at full level on the headphones: no second copy there
                        // 1.48: recover if subTr bounced onto phone speaker while headphones are still connected
                        if (subWrongDev && calib == null) {
                            subBadEvals++;
                            if (subBadEvals == 2) {
                                boolean ok = false;
                                try { ok = subTr.setPreferredDevice(phones); } catch (Throwable ignored) {}
                                DebugLogger.event("SUB_REBIND", "setPreferredDevice(" + Routes.describe(phones) + ")=" + ok + " da " + Live.subRouted);
                            } else if (subBadEvals >= 3 && now - lastSubRebindMs >= 5000) {
                                lastSubRebindMs = now;
                                subBadEvals = 0;
                                DebugLogger.event("SUB_REBIND", "ricreo subTr da " + Live.subRouted);
                                micPauseForOutput("SUB_REBIND");   // 1.45: safe mic pause before touching subTr
                                release(subTr); subTr = null; subDevId = -2; subWritten = 0;
                                dlSub.clear();
                                lastEval = 0;
                            }
                        } else {
                            subBadEvals = 0;
                        }
                        if (settlingForHq) note = "Assestamento routing USB-C / Bluetooth in corso…";
                        else if (st == 6) note = "La musica è finita sulle cuffie perché Android, collegando le cuffie, ha disattivato l'auto come uscita audio. Sto chiedendo al motore di riattivare «"
                                + (Live.carName.isEmpty() ? "l'auto" : Live.carName) + "» (tentativo " + routeTries + "/4). Copia sub in pausa per evitare l'eco.";
                        else if (st == 4 && bt == null) note = "La musica è sulle cuffie e l'auto non è un'uscita audio (il Bluetooth resta collegato, ma Android l'ha disattivata per la musica quando hai collegato le cuffie). "
                                + "Rimedio: tocca «Apri impostazioni Bluetooth» e tocca " + (Live.carName.isEmpty() ? "l'auto" : Live.carName)
                                + ", oppure avvia il motore (sorgente Sistema) che lo fa da solo. Copia sub in pausa per evitare l'eco.";
                        else if (st == 4) note = "La musica è sulle cuffie: copia sub in pausa per evitare l'eco. Riporta la musica sull'auto o attiva «L'app manda la musica all'auto».";
                        else if (st == 2 && !Live.origLowered) note = "Non riesco ad abbassare l'originale sulle cuffie: copia sub in pausa per evitare l'eco. L'auto riceve la copia dell'app.";
                        else if (st == 8 && !Live.subMuted && Live.delayMs < 0) note = "Android Auto attivo: il ritardo negativo richiede Bluetooth; usa ritardo ≥ 0 ms per allineare il sub.";
                        else if (st == 8 && !Live.subMuted) note = "Android Auto attivo: musica e navigatore vanno diretti sull'auto, il sub suona su USB-C (ritardo + per allinearlo).";
                        else if (Live.subMuted) note = "Android ha mandato la copia su «" + Live.subRouted + "» invece che sulle cuffie: copia in pausa per evitare l'eco.";
                    }

                    // --- car copy (only state 2) ---
                    if (st == 2 || st == 7) {
                        int wantCarUsage = st == 7 ? AudioAttributes.USAGE_MEDIA : AudioAttributes.USAGE_ALARM;
                        if (carTr == null || bt.getId() != carDevId || wantCarUsage != carUsageCur) {
                            release(carTr);
                            // USAGE_ALARM, not MEDIA: in state 2 STREAM_MUSIC is at the minimum on purpose
                            // (to silence the original on the headphones), a MEDIA copy would follow it.
                            // 1.16: in HQ the Bluetooth copy uses the media stream, like the original that Android plays
                            // directly when the headphones are unplugged. The alarm stream is lowered by Android on
                            // headsets/A2DP while music plays (AOSP: -6 dB), so the copy came out quieter.
                            carUsageCur = wantCarUsage;
                            carTr = Routes.track(rate, carUsageCur, bt, false);
                            carDevId = bt.getId();
                            carTrBornMs = now;
                            carWritten = 0; carLastUr = carTr.getUnderrunCount();
                            carHighOutSince = 0; wdUrWinMs = 0; wdUrBase = carLastUr;
                            wdDropsWinMs = 0; wdDropsBase = Live.drops;
                            wdCarWrittenPrev = 0; wdStallEvals = 0;
                            carCap = carTr.getBufferCapacityInFrames();
                            carTarget = Math.min(carCap, st == 7 ? rate / 10 : rate / 20);   // 50 ms (100 ms in HQ: no crackle on the speaker)
                            carTargetInit = carTarget;
                            resetCarLock();   // 1.25
                            resetWiredSync();   // 1.26
                            carTr.setBufferSizeInFrames(carTarget);
                            dlCar.clear();
                            carHp.reset();
                        }
                        AudioDeviceInfo rd = carTr.getRoutedDevice();
                        Live.carReq = Routes.describe(bt);
                        Live.carRouted = rd == null ? "(non ancora noto)" : Routes.describe(rd);
                        Live.carMatch = rd == null ? 0 : (Routes.isBt(rd.getType()) ? 1 : -1);
                        Live.carMuted = rd != null && !Routes.isBt(rd.getType());
                        Live.carActive = true;
                        Live.carStream = carUsageCur == AudioAttributes.USAGE_MEDIA ? "musica (come l'originale)" : "sveglia (non segue il volume musica)";
                        if (st == 7 && calib == null) {
                            // 1.48: fast misroute recovery via CAR_WATCHDOG before giving up HQ
                            carBadEvals = Live.carMuted ? carBadEvals + 1 : 0;
                            if (carBadEvals == 2 && now - lastCarRecoveryMs >= 7000) {
                                lastCarRecoveryMs = now;
                                DebugLogger.event("CAR_WATCHDOG", "misroute: " + Live.carRouted);
                                release(carTr); carTr = null; carDevId = -2; carWritten = 0;
                                Live.calibratedDiffMs = Integer.MIN_VALUE;   // 1.55: re-lock wiredSync cleanly
                                resetCarLock(); resetWiredSync(); dlCar.clear(); carHp.reset();
                                lastEval = 0;
                            } else if (carBadEvals >= 4) {
                                hqBlockUntil = now + 60000;
                                Live.hqMsg = "La copia per la cassa non arriva al Bluetooth (va su «" + Live.carRouted + "»): torno all'originale senza ritardo per 60 s.";
                                return 3;
                            }
                        }
                        if (Live.carMuted) {
                            Live.carState = "IN PAUSA: Android la manda su «" + Live.carRouted + "» invece che sull'auto";
                            Live.carGets = "NIENTE (la copia è in pausa: Android la mandava su «" + Live.carRouted + "»)";
                            note = "La copia per l'auto non va al Bluetooth (va su «" + Live.carRouted + "»): in pausa per evitare l'eco.";
                        } else if (rd == null) {
                            Live.carState = "ATTIVA, in attesa che Android confermi l'uscita";
                            Live.carGets = "copia dell'app (uscita non ancora confermata da Android)";
                        } else {
                            Live.carState = "ATTIVA verso l'auto";
                            Live.carGets = (st == 7 ? "copia dell'app a qualità piena (48 kHz stereo), ritardata, su " : "copia dell'app, suona su ") + Live.carRouted;
                        }
                    } else {
                        if (carTr != null) { release(carTr); carTr = null; carDevId = -2; }
                        Live.carActive = false; Live.carMuted = false;
                        Live.carReq = "-"; Live.carRouted = "-"; Live.carMatch = 0; Live.carLevel = 0f; Live.carStream = "-";
                        if (st == 8) { Live.carState = "Android Auto attivo (audio diretto sull'auto)"; Live.carGets = "l'originale via Android Auto (l'app non lo tocca)"; }
                        else if (st == 1) { Live.carState = "non serve: l'originale suona già sull'auto"; Live.carGets = "l'originale (lo manda Android) su " + Live.origDev; }
                        else if (st == 3) { Live.carState = "non serve: nessuna cuffia collegata"; Live.carGets = bt != null ? "dipende da Android (l'app non tocca l'auto)" : "niente: l'auto non è un'uscita audio"; }
                        else if (st == 6) { Live.carState = "NON ATTIVA: sto riattivando l'auto come uscita"; Live.carGets = "NIENTE per ora"; }
                        else if (st == 5) { Live.carState = "NON ATTIVA"; Live.carGets = "NIENTE: l'originale suona su " + Live.origDev; }
                        else if (bt == null) { Live.carState = "NON ATTIVA: l'auto non compare tra le uscite audio del telefono"; Live.carGets = "NIENTE"; }
                        else { Live.carState = "NON ATTIVA: «L'app manda la musica all'auto» è spento"; Live.carGets = "NIENTE"; }
                        // Do not call setStreamVolume here: the music stream now belongs to the car, it would change the car level.
                        // The headphone level stays where the app put it; the sub copy uses the alarm stream meanwhile.
                    }

                    try {
                        Live.musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                        Live.musicVolMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                        Live.alarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
                        Live.alarmVolMax = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                    } catch (Exception ignored) {}

                    if (Live.followVol && st == 1) {
                        int mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), ix = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                        follow = ix <= 0 || mx <= 0 ? 0f : (float) Math.pow(10, -40.0 * (1.0 - (double) ix / mx) / 20.0);
                    } else follow = 1f;

                    if (note.isEmpty() && now - Live.startedMs > 6000 && now - Live.lastSoundMs > 5000)
                        note = sys ? "Nessun suono catturato: Spotify è in riproduzione?"
                                : "Nessun suono catturato. Se Spotify sta suonando, Spotify blocca la cattura «Normale»: usa la sorgente «Sistema».";
                    Live.note = note;
                }

                // keep the headphone buffer large; do not shrink it back to the low-latency size
                if (now - lastAdapt > 250) {
                    lastAdapt = now;
                    if (subTr != null) {
                        int ur = subTr.getUnderrunCount();
                        if (ur > subLastUr) {
                            if (subLL) subTarget = Math.min(Math.min(subCap, rate / 15), subTarget + rate / 200);   // 1.37: +5 ms per underrun, max ~66 ms
                            else subTarget = Math.min(subCap, Math.max(subTarget, rate / 5));
                            subLastUr = ur;
                        }
                        if (subTarget > 0 && subTr.getBufferSizeInFrames() < subTarget) subTr.setBufferSizeInFrames(subTarget);
                        Live.underruns = ur;
                    }
                    if (carTr != null) {
                        int ur = carTr.getUnderrunCount();
                        if (ur > carLastUr) {
                            // 1.25: in Wi-Fi mode the car buffer may grow at most 50 ms above its initial size
                            // 1.26: same cap in every mode (USB-C / jack too)
                            int maxT = carTargetInit > 0 ? Math.min(carCap, carTargetInit + rate / 20) : carCap;
                            carTarget = Math.min(maxT, carTarget + rate / 100); carLastUr = ur;
                        }
                        if (carTr.getBufferSizeInFrames() != carTarget) carTr.setBufferSizeInFrames(carTarget);
                    }
                }

                // ---- read one chunk of captured audio ----
                int n, start = 0;
                if (sys) {
                    int bytes = bpms * chunkMs;
                    readFully(sin, raw, 0, bytes);
                    int avail = sin.available() & frameMask;
                    final int qMs = subLL ? 60 : maxQueueMs, kMs = subLL ? 20 : keepMs;   // 1.37: in AA non accumulare ritardo in cattura
                    if (avail > qMs * bpms) {
                        long skip = avail - (long) kMs * bpms;
                        discardFully(sin, skip & frameMask);
                        Live.drops++;
                        if (wifiWas) WifiLink.noteDroppedNs((skip & frameMask) * 1_000_000L / bpms);   // 1.25
                    } else if (avail > 0) {
                        int extra = Math.min(avail, raw.length - bytes) & frameMask;
                        readFully(sin, raw, bytes, extra);
                        bytes += extra;
                    }
                    int m = bytes / 2;
                    if (hq) {
                        for (int i = 0; i < m; i++) buf[i] = (short) ((raw[2 * i] & 0xff) | (raw[2 * i + 1] << 8));
                        n = m;   // already 48 kHz interleaved stereo
                    } else {
                        for (int i = 0; i < m; i++) mono[i] = (short) ((raw[2 * i] & 0xff) | (raw[2 * i + 1] << 8));
                        n = up.process(mono, m, buf);
                    }
                } else {
                    n = rec.read(buf, 0, chunk, AudioRecord.READ_BLOCKING);
                    if (n < 0) { Live.lastError = "Cattura: errore lettura " + n; return 0; }
                    if (n == 0) continue;
                    int m = rec.read(buf, n, buf.length - n, AudioRecord.READ_NON_BLOCKING);
                    if (m > 0) n += m;
                    if (n > maxQueue) { start = (n - keep) & ~1; Live.drops++; }
                }
                int len = n - start;
                int pk = Audio.peak(buf, start, len);
                Live.level = pk / 32768f;
                // 1.36: RMS dell'audio catturato su ~500 ms (CSV in_rms)
                for (int i = start; i < start + len; i++) { long v = buf[i]; rmsSum += v * v; }
                rmsN += len;
                long rnow = SystemClock.elapsedRealtime();
                if (rnow - rmsT0 >= 500) { Live.inRms = rmsN > 0 ? (int) Math.min(32767, Math.sqrt((double) rmsSum / rmsN)) : 0; rmsSum = 0; rmsN = 0; rmsT0 = rnow; }
                if (MicSync.isActiveForState()) MicSync.pushCapturePcm(buf, start, len, rate, rnow);   // 1.55: active only in st=8
                if (pk > 200) Live.lastSoundMs = SystemClock.elapsedRealtime();

                // 1.27: acoustic auto-calibration ("tic tac") using the live carTr & subTr tracks
                if (calib == null && AutoCalib.consumeRequest()) {
                    if (carTr == null || Live.carMuted) {
                        AutoCalib.fail("Auto (Bluetooth) non attiva: collega il Bluetooth e riprova");
                    } else if ((!wifiWas && subTr == null) || Live.subMuted) {
                        AutoCalib.fail("Sub non attivo: collega il cavo sub e riprova");
                    } else if (wifiWas && WifiLink.target() == null) {
                        AutoCalib.fail("Mate 10 non trovato in Wi-Fi");
                    } else {
                        int kBaseCal = carTargetInit > 0 ? carTargetInit : carTarget;
                        int kCal = (kBaseCal > 0 ? kBaseCal * 1000 / rate : 100) + HQ_CAP_EST_MS;
                        subTrOutMsBefore = -1; calSubOutMs = -1;
                        if (!wifiWas && subTr != null) {
                            subTrOutMsBefore = outMs(subTr, subWritten, rate, ts);
                            if (subTrOutMsBefore < 0) subTrOutMsBefore = Live.subOutMs;
                        }
                        Live.calibGuardNote = "";
                        if (!wifiWas && subTr != null && subTrOutMsBefore >= 0 && subTrOutMsBefore < 40) {
                            // 1.34: subTr just recreated (not settled): use the last steady buffer instead of a bogus ~15 ms
                            int steady = Live.subSteadyMs >= 40 ? Live.subSteadyMs : (subTarget > 0 ? subTarget * 1000 / rate / 2 : 100);
                            Live.calibGuardNote = "subOutMs " + subTrOutMsBefore + " ms < 40 (traccia sub di " + (now - subTrBornMs)
                                    + " ms): uso " + steady + " ms stabile";
                            subTrOutMsBefore = steady;
                        }
                        // 1.54: close AutoVol/MicSync cleanly BEFORE opening AutoCalib's AudioRecord
                        // (no Thread.sleep in the audio loop, no pause/flush/setPreferredDevice on subTr or carTr).
                        AutoVol.outputReady = false;
                        micArmed = false;
                        MicSync.stopWorker();
                        AutoVol.stop();
                        calib = AutoCalib.Session.start(SubService.this, rate, wifiWas, hq, kCal);
                        if (calib != null) {
                            calib.setWiredBuffers(subTrOutMsBefore, -1, false);
                            calib.noteRoutes(calibRoute(subTr, wifiWas), calibRoute(carTr, false), true);
                        }
                    }
                }
                // 1.54: inject calibration signals right at the Spotify input stage so both carTr and subTr
                // flow through the exact same DelayLine -> writeAll -> telemetry pipeline as normal Spotify audio.
                boolean calActive = false;
                if (calib != null) {
                    if (AutoCalib.isCancelRequested()) {
                        calib.abort("Autocalibrazione annullata");
                        calib = null;
                        dlCar.clear();
                        dlSub.clear();
                    } else if (carTr == null || (!wifiWas && subTr == null)) {
                        calib.abort("Uscita audio disconnessa durante la calibrazione");
                        calib = null;
                        dlCar.clear();
                        dlSub.clear();
                    } else {
                        calib.fillChunk(calCarIn, calSubIn, len);
                        calib.noteRoutes(calibRoute(subTr, wifiWas), calibRoute(carTr, false), false);
                        calActive = true;
                    }
                }

                // 1.12: the sub copy carries a fixed 1000 ms reserve, so a negative setting can make the sub play
                // earlier relative to the Bluetooth original (which the app does not touch). Relative meaning:
                // sub applied = max(0, 1000 + d); when the app sends the car copy, car applied = max(0, -d - 1000).
                int d = Live.delayMs + MicSync.offsetMs();   // 1.44: 0 esatto quando auto_sync_enabled e' OFF
                // 1.26: wired (USB-C / jack) HQ: feedforward compensation of the measured output-latency difference.
                // Live.delayMs (the user's slider) is never modified.
                boolean wiredComp = !wifiWas && hq && subTr != null && carTr != null;
                if (!wiredComp) { compCur = 0; compTarget = 0; }
                else {
                    int chunkNowMs = Math.max(1, len / 2 * 1000 / rate);
                    int step = Math.max(1, Math.round(3f * chunkNowMs / 20f));   // ~3 ms per 20 ms of audio
                    if (compCur < compTarget) compCur = Math.min(compTarget, compCur + step);
                    else if (compCur > compTarget) compCur = Math.max(compTarget, compCur - step);
                }
                int dEff = wiredComp ? d + compCur : d;
                int subDelay, carDelay;
                if (Live.state == 8 && !wifiWas) {
                    // 1.36: Android Auto: + ritarda il sub, il negativo non si può applicare (sub a 0 ms)
                    subDelay = Math.max(0, Math.min(3000, d));
                    carDelay = 0;
                } else if (wifiWas && hq) {
                    // 1.20: the Mate 10 plays every packet 2000 ms after capture (shared clock). The car copy is delayed
                    // by 2000 - d ms, so d = 0 starts both about together and the sign stays as in 1.16:
                    // +1 ms = sub later (car earlier), -1 ms = sub earlier (car later).
                    // 1.21: d - 2000 was <= 0 over the whole slider (-2000..+2000), so the sub delay was always 0 and,
                    // at d = +2000, the car delay was 0 too (slider had no effect). Now d = 0 -> car 2000 ms, sub 0 ms;
                    // d > 0 delays the Wi-Fi sub copy by d (car stays at 2000); d < 0 delays the car copy by 2000 - d (up to 4000 ms).
                    // 1.22: 5 s buffer on the Mate 10: d = 0 -> car 5000 ms, sub 0 ms; d > 0 delays the Wi-Fi sub copy by d
                    // (car stays at 5000); d < 0 delays the car copy by 5000 - d (up to 7000 ms).
                    subDelay = Math.max(0, Math.min(2000, d));
                    carDelay = carTr != null ? Math.max(0, Math.min(WIFI_CAR_MAX_MS, 5000 - Math.min(0, d))) : 0;
                } else if (hq) {
                    // 1.13: below -1000 the speaker gets the app's copy. Both copies now share the capture latency, while
                    // in normal mode only the headphones had it: K keeps the control roughly continuous at -1000.
                    int x = -1000 - dEff;   // 1.26: dEff = d (+ compensation on USB-C / jack)
                    // 1.26: K from the initial car buffer (frozen at track creation), not from carTarget which grows on underruns
                    int kBase = carTargetInit > 0 ? carTargetInit : carTarget;
                    int k = (kBase > 0 ? kBase * 1000 / rate : 100) + HQ_CAP_EST_MS;
                    subDelay = Math.max(0, Math.min(3000, k - x));
                    carDelay = carTr != null ? Math.max(0, Math.min(2000, x - k)) : 0;
                } else {
                    subDelay = Math.max(0, Math.min(3000, 1000 + d));
                    carDelay = carTr != null ? Math.max(0, -d - 1000) : 0;
                }
                if (calActive) { subDelay = 0; carDelay = 0; }
                Live.subDelayApplied = subDelay;
                Live.carDelayApplied = carDelay;

                final short[] subIn = calActive ? calSubIn : buf;
                final int subInOff = calActive ? 0 : start;
                final short[] carIn = calActive ? calCarIn : buf;
                final int carInOff = calActive ? 0 : start;
                int calSubPk = 0, calCarPk = 0;

                if (wifiWas) {
                    // 1.19: same delay line, volume, phase inversion and mute as the headphone copy, sent by UDP.
                    dlSub.process(subIn, subInOff, outSub, len, DelayLine.samplesFor(subDelay, rate));
                    if (!calActive) Audio.gain(outSub, len, Live.subVolPct / 100f * follow * Live.masterVolPct / 100f * AutoVol.mult());   // 1.23 + 1.43
                    if (!calActive && Live.invert) for (int i = 0; i < len; i++) outSub[i] = (short) Math.max(-32767, Math.min(32767, -outSub[i]));
                    if (Live.subMuted) java.util.Arrays.fill(outSub, 0, len, (short) 0);
                    if (calActive) calSubPk = Audio.peak(outSub, 0, len);
                    WifiLink.send(outSub, 0, len & ~1, rate);
                } else if (subTr != null) {
                    dlSub.process(subIn, subInOff, outSub, len, DelayLine.samplesFor(subDelay, rate));
                    float g = Live.subVolPct / 100f * follow * Live.masterVolPct / 100f * AutoVol.mult();   // 1.23 + 1.43
                    // Low-pass del sub rimosso: la copia in cuffia resta il segnale catturato, solo col volume.
                    if (!calActive) Audio.gain(outSub, len, g);
                    if (!calActive && Live.invert) for (int i = 0; i < len; i++) outSub[i] = (short) Math.max(-32767, Math.min(32767, -outSub[i]));
                    if (Live.subMuted) java.util.Arrays.fill(outSub, 0, len, (short) 0);
                    if (calActive) calSubPk = Audio.peak(outSub, 0, len);
                    int w = writeAll(subTr, outSub, len);
                    if (w < 0) { release(subTr); subTr = null; lastEval = 0; } else subWritten += w / 2;
                }
                if (!calActive) micGateTick(subTr, subWritten, subTrBornMs, wifiWas, SystemClock.elapsedRealtime());   // 1.45
                if (carTr != null) {
                    dlCar.process(carIn, carInOff, outCar, len, DelayLine.samplesFor(carDelay, rate));
                    if (!calActive) {
                        Audio.gain(outCar, len, Live.carVolPct / 100f * Live.masterVolPct / 100f);   // 1.23: volume unico
                        if (hq && !Live.carMuted) { carHp.setup(rate, 75); carHp.process(outCar, len); }   // 1.55: 75 Hz HPF on carTr (st=7)
                    }
                    if (Live.carMuted) java.util.Arrays.fill(outCar, 0, len, (short) 0);
                    int carPkNow = Audio.peak(outCar, 0, len);
                    Live.carLevel = carPkNow / 32768f;
                    if (calActive) calCarPk = carPkNow;
                    int carLen = len;
                    if (wifiWas && hq && !calActive) carLen = carTrim(outCar, len, rate);   // 1.25 fallback only
                    int w = writeAll(carTr, outCar, carLen);
                    if (w < 0) { release(carTr); carTr = null; lastEval = 0; } else carWritten += w / 2;
                }
                if (calActive) calib.notePeaks(calCarPk, calSubPk);
                if (now - lastLat > 500) {
                    lastLat = now;
                    int so = outMs(subTr, subWritten, rate, ts);
                    // 1.11: the buffer holds at most ~250 ms. More means frames thrown away when Android rebuilt the
                    // track (route change): count them as lost and stop showing them as delay.
                    // 1.33: queued frames are capped by subTarget (~200 ms), not by the larger capacity subCap
                    int capMs = subTarget > 0 ? subTarget * 1000 / rate : (subCap > 0 ? subCap * 1000 / rate : 250);
                    boolean soLost = false;
                    // 1.48: skip trim during first 1000 ms after SUB_RECREATE and never drive subWritten negative
                    if (subTr != null && so > capMs + 60 && now - subTrBornMs >= 1000) {
                        int lost = so - capMs;
                        subWritten = Math.max(0, subWritten - (long) lost * rate / 1000);
                        Live.subLostMs += lost;
                        so = capMs;
                        soLost = true;
                    }
                    if (subTr != null && (so < 0 || so > capMs + 60)) soLost = true;
                    Live.subOutMs = wifiWas ? -1 : so;
                    if (!wifiWas && subTr != null && !soLost && so >= 40 && now - subTrBornMs > 2000) Live.subSteadyMs = so;   // 1.34
                    Live.carOutMs = outMs(carTr, carWritten, rate, ts);
                    publishTelemetry(subTr, carTr, subWritten, carWritten, ts);   // 1.34
                    if (!calActive) {
                        carLockUpdate(carTr, Live.carOutMs, rate, now, hq && carTr != null);   // 1.25 (Wi-Fi); 1.26 also wired HQ
                        wiredSyncUpdate(now, !wifiWas && hq && subTr != null && carTr != null, so, soLost, Live.carOutMs);   // 1.26
                    }

                    // 1.48: automatic carTr stall / A2DP wedge watchdog in st=7 (cooldown 7 s, active after 2 s)
                    if (hq && carTr != null && calib == null && now - carTrBornMs >= 2000) {
                        String wdReason = null;
                        if (Live.carOutMs > 1200 && !Live.carMuted) {
                            if (carHighOutSince == 0) carHighOutSince = now;
                            else if (now - carHighOutSince >= 2500)
                                wdReason = "carOutMs=" + Live.carOutMs + "ms per " + (now - carHighOutSince) + "ms";
                        } else {
                            carHighOutSince = 0;
                        }
                        int curUr = Live.carUnderruns;
                        if (wdUrWinMs == 0 || now - wdUrWinMs > 3000) { wdUrWinMs = now; wdUrBase = curUr; }
                        else if (wdReason == null && curUr - wdUrBase >= 10) {
                            wdReason = "carUnderrun +" + (curUr - wdUrBase) + " in " + (now - wdUrWinMs) + "ms";
                        }
                        int curDrops = Live.drops;
                        if (wdDropsWinMs == 0 || now - wdDropsWinMs > 3000) { wdDropsWinMs = now; wdDropsBase = curDrops; }
                        else if (wdReason == null && curDrops - wdDropsBase >= 15) {
                            wdReason = "drops +" + (curDrops - wdDropsBase) + " in " + (now - wdDropsWinMs) + "ms";
                        }
                        if (Live.inRms > 200 && !Live.carMuted) {
                            if (carWritten - wdCarWrittenPrev < rate / 20) wdStallEvals++;
                            else wdStallEvals = 0;
                            if (wdReason == null && wdStallEvals >= 4)
                                wdReason = "carWritten fermo (" + carWritten + ") inRms=" + Live.inRms;
                        } else {
                            wdStallEvals = 0;
                        }
                        wdCarWrittenPrev = carWritten;
                        if (wdReason != null && now - lastCarRecoveryMs >= 7000) {
                            lastCarRecoveryMs = now;
                            DebugLogger.event("CAR_WATCHDOG", wdReason);
                            release(carTr); carTr = null; carDevId = -2; carWritten = 0;
                            carHighOutSince = 0; wdUrWinMs = 0; wdDropsWinMs = 0; wdStallEvals = 0;
                            Live.calibratedDiffMs = Integer.MIN_VALUE;   // 1.55: re-lock wiredSync cleanly
                            resetCarLock(); resetWiredSync(); dlCar.clear(); carHp.reset();
                            lastEval = 0;
                        }
                    } else {
                        carHighOutSince = 0; wdUrWinMs = 0; wdDropsWinMs = 0; wdStallEvals = 0;
                        wdCarWrittenPrev = carWritten;
                    }
                }
                if (calActive && calib != null && calib.isDone()) {
                    final int snapCarOut = Live.carOutMs;
                    final int snapSubOut = subTrOutMsBefore >= 0 && !wifiWas ? subTrOutMsBefore : Live.subOutMs;
                    // 1.55: revert 1.48/1.49 carRecreated — keep active carTr and save live carOut - subOut like 1.39
                    final boolean snapWiredHq = !wifiWas && hq;
                    final AutoCalib.Session finished = calib;
                    calib = null;
                    dlCar.clear();
                    dlSub.clear();
                    carHp.reset();
                    finished.finishAsync((dNew, tCar, tSub) ->
                            applyCalibrationResult(dNew, snapCarOut, snapSubOut, snapWiredHq));
                }
            }
            return 0;
        } catch (IOException e) {
            if (!running) return 0;
            Live.lastError = "Motore: " + e.getMessage();
            return sys ? 2 : 0;
        } catch (Throwable e) {
            Live.lastError = "Errore: " + e;
            return 0;
        } finally {
            if (calib != null) { calib.abort("Calibrazione interrotta"); calib = null; }
            if (calSubTr != null) { release(calSubTr); calSubTr = null; }
            if (rec != null) try { rec.release(); } catch (Exception ignored) {}
            if (subTr != null) micPauseForOutput("SESSION_END");   // 1.45/1.48: safe mic pause before releasing USB-C subTr
            release(subTr);
            release(carTr);
            if (sock != null) try { sock.close(); } catch (Exception ignored) {}
            sysSocket = null;
            Live.carActive = false;
            Live.hq = false;
        }
    }

    /** 1.30: short description of a calibration output route, with play state. */
    private static String calibRoute(AudioTrack t, boolean wifi) {
        if (wifi) return "Wi-Fi (Mate 10)";
        if (t == null) return "nessuna uscita";
        try {
            AudioDeviceInfo rd = t.getRoutedDevice();
            String s = rd == null ? "non ancora noto" : Routes.describe(rd);
            int ps = t.getPlayState();
            return s + (ps == AudioTrack.PLAYSTATE_PLAYING ? "" : " (NON in riproduzione: stato " + ps + ")");
        } catch (Throwable e) {
            return "errore lettura uscita";
        }
    }

    /** 1.45: chiude mic (MicSync+AutoVol) prima di aprire/chiudere l'uscita USB-C, con pausa 150 ms. */
    private volatile boolean micArmed = false;
    private void micPauseForOutput(String why) {
        boolean was = AutoVol.isActive();
        AutoVol.outputReady = false;
        micArmed = false;
        MicSync.stopWorker();
        AutoVol.stop();
        if (was) {
            DebugLogger.event("MIC_GATE", "PAUSA " + why);
            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
        }
    }

    /** 1.45: apre il mic solo quando l'uscita sub suona stabile da >= 1.5 s. */
    private void micGateTick(AudioTrack subTr, long subWritten, long bornMs, boolean wifi, long now) {
        if (micArmed || !running || stopping) return;
        boolean ready;
        if (subTr != null) {
            int ps;
            try { ps = subTr.getPlayState(); } catch (Throwable e) { ps = -1; }
            ready = ps == AudioTrack.PLAYSTATE_PLAYING && subWritten > 0 && now - bornMs >= 1500;
        } else {
            ready = wifi && now - Live.startedMs >= 1500;
        }
        if (!ready) return;
        micArmed = true;
        AutoVol.outputReady = true;
        final android.content.Context ac = getApplicationContext();
        if (!AutoVol.needsMic()) return;
        DebugLogger.event("MIC_GATE", "APRO mic (uscita sub stabile)");
        new Thread(() -> {
            AutoVol.syncWithService(ac, true);
            MicSync.syncWithService(ac, true);
        }, "mic-gate").start();
    }

    private void shutdown() {
        if (stopping) return;
        stopping = true;
        running = false;
        micPauseForOutput("STOP");   // 1.45: mic chiuso prima dell'uscita
        DebugLogger.event("STOP", Live.lastError);   // 1.34
        Socket s = sysSocket;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
        Thread t = thread;
        if (t != null) try { t.join(800); } catch (InterruptedException ignored) {}
        if (projection != null) { try { projection.stop(); } catch (Exception ignored) {} projection = null; }
        if (prefSet) {
            prefSet = false;
            final android.content.Context ac = getApplicationContext();
            new Thread(() -> EngineClient.request(ac, "RESTORE", "", 3000), "route-restore").start();
        }
        restoreAlarmForAA();
        Live.running = false;
        Live.sysRunning = false;
        Live.state = 0;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        running = false;
        MicSync.stopWorker();   // 1.44
        AutoVol.stop();   // 1.43
        if (projection != null) try { projection.stop(); } catch (Exception ignored) {}
        restoreAlarmForAA();
        super.onDestroy();
    }
}
