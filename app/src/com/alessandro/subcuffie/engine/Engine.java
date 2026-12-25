package com.alessandro.subcuffie.engine;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.AttributionSource;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.os.Looper;
import android.os.Process;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Sub Cuffie "motore di sistema". Started through wireless ADB as the shell uid:
 *   CLASSPATH=base.apk app_process /system/bin com.alessandro.subcuffie.engine.Engine PORT TOKEN EXCLUDE_UID VERSION
 * Registers a PRIVILEGED playback-capture AudioPolicy (Android allows it only at 16 kHz mono PCM16),
 * loop-back + render (playback continues normally, e.g. to Android Auto), and streams raw PCM
 * (16 kHz, mono, s16le) to the app over 127.0.0.1:PORT after a token handshake.
 * Protocol (one line per request): "TOKEN\nPING\n" -> "OK <version> uid=<uid>\n";
 * "TOKEN\nQUIT\n" -> exits; "TOKEN\nCAPTURE\n" -> "OK 16000\n" then raw PCM until the socket closes.
 * 1.13: "TOKEN\nCAPTURE_HQ\n" -> "OK 48000 2\n" then 48 kHz stereo s16le. LOOP_BACK only (no render): the
 *       original is NOT played anywhere, the app replays it (delayed) to the Bluetooth speaker and the headphones.
 *       Not privileged (no 16 kHz limit). Loopback-only mixes match any media player (also Spotify). If the engine
 *       dies, AudioService drops the policy and the original goes back to its normal output.
 * 1.8 routing (one reply line, "OK ..." or "ERR ..."):
 *   "TOKEN\nROUTE_CAR\n<car name hint>\n" -> makes the connected car the active Bluetooth AUDIO device again
 *       (Bluetooth's ActiveDeviceManager clears it when a wired/USB headset is plugged in);
 *   "TOKEN\nPREFER_BT\n<hint>\n" -> preferred device for the media strategy = the A2DP output;
 *   "TOKEN\nRESTORE\n" -> removes that preference.
 */
public final class Engine {
    static final int RATE = 16000;
    private static String version = "?";
    private static int excludeUid = -1;
    private static final Object captureLock = new Object();
    private static volatile Socket activeCapture;

    private Engine() {}

    static void log(String s) {
        System.err.println("[SubCuffieEngine] " + s);
    }

    public static void main(String[] args) {
        try {
            int port = Integer.parseInt(args[0]);
            final String token = args[1];
            excludeUid = Integer.parseInt(args[2]);
            version = args.length > 3 ? args[3] : "?";
            try { Looper.prepareMainLooper(); } catch (Throwable ignored) {}
            Workarounds.apply();
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            bindOrReplace(ss, port);
            log("in ascolto su 127.0.0.1:" + port + " uid=" + Process.myUid() + " versione " + version);
            while (true) {
                final Socket s = ss.accept();
                new Thread(() -> handle(s, token), "client").start();
            }
        } catch (Throwable t) {
            log("errore fatale: " + t);
            System.exit(1);
        }
    }

    /**
     * 1.16: after a reinstall the app has a new token, so an engine left over from the previous install still holds
     * the port but ignores the new app ("bind failed: EADDRINUSE"). If the port is busy, stop the older engine
     * process of this same class (shell uid) and bind again. If the port is held by something else, fail as before.
     */
    private static void bindOrReplace(ServerSocket ss, int port) throws Exception {
        java.net.SocketAddress addr = new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
        try {
            ss.bind(addr, 4);
            return;
        } catch (java.net.BindException e) {
            log("porta " + port + " occupata (" + e.getMessage() + "): cerco un motore precedente");
        }
        int killed = killOtherEngines();
        log("motori precedenti fermati: " + killed);
        for (int i = 0; i < 20; i++) {
            Thread.sleep(150);
            try {
                ss.bind(addr, 4);
                log("porta " + port + " liberata");
                return;
            } catch (java.net.BindException ignored) {}
        }
        ss.bind(addr, 4);   // still busy: report the original error
    }

    private static int killOtherEngines() {
        int me = Process.myPid(), killed = 0;
        java.io.File[] procs = new java.io.File("/proc").listFiles();
        if (procs == null) return 0;
        for (java.io.File p : procs) {
            int pid;
            try { pid = Integer.parseInt(p.getName()); } catch (NumberFormatException e) { continue; }
            if (pid == me) continue;
            try (InputStream in = new java.io.FileInputStream(new java.io.File(p, "cmdline"))) {
                byte[] b = new byte[4096];
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                String cmd = new String(b, 0, n, StandardCharsets.UTF_8).replace('\0', ' ');
                if (cmd.contains("app_process") && cmd.contains("com.alessandro.subcuffie.engine.Engine")) {
                    log("fermo il motore precedente pid=" + pid);
                    Process.killProcess(pid);
                    killed++;
                }
            } catch (Throwable ignored) {}
        }
        return killed;
    }

    private static String readLine(InputStream in) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (sb.length() > 200) break;
            sb.append((char) c);
        }
        return sb.toString().trim();
    }

    private static void handle(Socket s, String token) {
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            if (!token.equals(readLine(in))) { s.close(); return; }
            String cmd = readLine(in);
            if ("PING".equals(cmd)) {
                out.write(("OK " + version + " uid=" + Process.myUid() + "\n").getBytes(StandardCharsets.UTF_8));
                s.close();
            } else if ("QUIT".equals(cmd)) {
                out.write("BYE\n".getBytes(StandardCharsets.UTF_8));
                s.close();
                log("QUIT ricevuto");
                try { restore(); } catch (Throwable ignored) {}
                System.exit(0);
            } else if ("ROUTE_CAR".equals(cmd) || "PREFER_BT".equals(cmd) || "RESTORE".equals(cmd)) {
                String arg = "RESTORE".equals(cmd) ? "" : readLine(in);
                String r;
                try {
                    r = "ROUTE_CAR".equals(cmd) ? routeCar(arg) : "PREFER_BT".equals(cmd) ? preferBt() : restore();
                } catch (Throwable t) {
                    Throwable c = t.getCause() != null ? t.getCause() : t;
                    r = "ERR " + c;
                }
                log(cmd + " " + arg + " -> " + r);
                out.write((r.replace('\n', ' ') + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                s.close();
            } else if ("CAPTURE".equals(cmd) || "CAPTURE_HQ".equals(cmd)) {
                s.setSoTimeout(0);
                capture(s, out, "CAPTURE_HQ".equals(cmd));
            } else {
                s.close();
            }
        } catch (Throwable t) {
            log("client: " + t);
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    // ---------------- 1.8: routing to the car ----------------

    private static final Object routeLock = new Object();
    private static Object prefStrategy;   // AudioProductStrategy with our preference, to remove it later

    private static String adapterWhy = "";

    private static String why(Throwable t) {
        if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) t = t.getCause();
        String m = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
        return m.replace('\n', ' ');
    }

    private static void addWhy(String w) {
        adapterWhy = adapterWhy.isEmpty() ? w : adapterWhy + "; " + w;
    }

    /**
     * 1.9: on the phone, 1.8 got null here ("ERR Bluetooth non disponibile") while the JBL was playing.
     * Try BluetoothManager.getAdapter() from the fake shell context first, then the 1.8 methods.
     */
    /**
     * 1.10: on the phone every normal getter returned null, which is what Android does when
     * BluetoothFrameworkInitializer has no BluetoothServiceManager. app_process does not always
     * register it. Register one, then ask again. If that still fails, build the adapter from the
     * bluetooth_manager binder.
     */
    private static void registerBluetoothServiceManager() {
        try {
            Class<?> init = Class.forName("android.bluetooth.BluetoothFrameworkInitializer");
            Method get = init.getDeclaredMethod("getBluetoothServiceManager");
            get.setAccessible(true);
            Object cur = get.invoke(null);
            if (cur != null) {
                addWhy("servizio Bluetooth già registrato");
                return;
            }
            Class<?> bsm = Class.forName("android.os.BluetoothServiceManager");
            java.lang.reflect.Constructor<?> c = bsm.getDeclaredConstructor();
            c.setAccessible(true);
            Object created = c.newInstance();
            Method set = init.getDeclaredMethod("setBluetoothServiceManager", bsm);
            set.setAccessible(true);
            set.invoke(null, created);
            addWhy("servizio Bluetooth registrato dal motore");
        } catch (Throwable t) {
            addWhy("registrazione Bluetooth: " + why(t));
        }
    }

    private static BluetoothAdapter adapterFromBinder() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getDeclaredMethod("getService", String.class);
            get.setAccessible(true);
            Object binder = get.invoke(null, "bluetooth_manager");
            if (binder == null) {
                addWhy("binder bluetooth_manager assente");
                return null;
            }
            Class<?> stub = Class.forName("android.bluetooth.IBluetoothManager$Stub");
            Object svc = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            if (svc == null) {
                addWhy("IBluetoothManager assente");
                return null;
            }
            Class<?> ibm = Class.forName("android.bluetooth.IBluetoothManager");
            java.lang.reflect.Constructor<?> ctor = BluetoothAdapter.class.getDeclaredConstructor(ibm, AttributionSource.class);
            ctor.setAccessible(true);
            Object a = ctor.newInstance(svc, FakeContext.get().getAttributionSource());
            if (a != null) return (BluetoothAdapter) a;
            addWhy("costruttore adapter nullo");
        } catch (Throwable t) {
            addWhy("binder: " + why(t));
        }
        return null;
    }

    private static BluetoothAdapter tryCreate() {
        try {
            AttributionSource as = FakeContext.get().getAttributionSource();
            Method m = BluetoothAdapter.class.getDeclaredMethod("createAdapter", AttributionSource.class);
            m.setAccessible(true);
            Object a = m.invoke(null, as);
            if (a != null) return (BluetoothAdapter) a;
            addWhy("createAdapter nullo");
        } catch (Throwable t) {
            addWhy("createAdapter: " + why(t));
        }
        try {
            android.bluetooth.BluetoothManager bm = FakeContext.get().getSystemService(android.bluetooth.BluetoothManager.class);
            if (bm == null) addWhy("BluetoothManager nullo");
            else {
                BluetoothAdapter a = bm.getAdapter();
                if (a != null) return a;
                addWhy("BluetoothManager.getAdapter() nullo");
            }
        } catch (Throwable t) {
            addWhy("BluetoothManager: " + why(t));
        }
        try {
            BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
            if (a != null) return a;
            addWhy("getDefaultAdapter() nullo");
        } catch (Throwable t) {
            addWhy("getDefaultAdapter: " + why(t));
        }
        return null;
    }

    private static BluetoothAdapter adapter() {
        adapterWhy = "";
        BluetoothAdapter a = tryCreate();
        if (a != null) return a;
        registerBluetoothServiceManager();
        a = tryCreate();
        if (a != null) return a;
        a = adapterFromBinder();
        if (a != null) return a;
        log("adapter non trovato: " + adapterWhy);
        return null;
    }

    private static boolean isConnected(BluetoothDevice d) {
        try {
            Object o = BluetoothDevice.class.getMethod("isConnected").invoke(d);
            return o instanceof Boolean && (Boolean) o;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean looksLikeAudio(BluetoothDevice d) {
        try {
            BluetoothClass c = d.getBluetoothClass();
            if (c != null && c.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO) return true;
        } catch (Throwable ignored) {}
        try {
            android.os.ParcelUuid[] u = d.getUuids();
            if (u != null) for (android.os.ParcelUuid x : u)
                if (x.toString().toLowerCase().startsWith("0000110b")) return true;   // A2DP sink
        } catch (Throwable ignored) {}
        return false;
    }

    private static AudioManager audio() {
        return FakeContext.get().getSystemService(AudioManager.class);
    }

    private static AudioDeviceInfo a2dpOut(AudioManager am) {
        if (am == null) return null;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return d;
        return null;
    }

    /** Sets the connected car back as active Bluetooth AUDIO device (A2DP only, calls untouched). */
    static String routeCar(String hint) throws Exception {
        synchronized (routeLock) {
            AudioManager am = audio();
            AudioDeviceInfo cur = a2dpOut(am);
            if (cur != null) return "OK auto già attiva come uscita: " + cur.getProductName();
            BluetoothAdapter ad = adapter();
            if (ad == null) return "ERR Bluetooth non disponibile (" + adapterWhy + ")";
            if (!ad.isEnabled()) return "ERR Bluetooth spento";
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            BluetoothDevice byName = null, audio = null, any = null;
            StringBuilder seen = new StringBuilder();
            if (bonded != null) for (BluetoothDevice d : bonded) {
                if (!isConnected(d)) continue;
                String n = String.valueOf(d.getName());
                if (seen.length() > 0) seen.append(", ");
                seen.append(n);
                if (hint != null && !hint.isEmpty() && n.equalsIgnoreCase(hint)) byName = d;
                if (audio == null && looksLikeAudio(d)) audio = d;
                if (any == null) any = d;
            }
            BluetoothDevice car = byName != null ? byName : audio != null ? audio : any;
            if (car == null) return "ERR nessun dispositivo Bluetooth collegato";
            boolean ok;
            Method set = BluetoothAdapter.class.getMethod("setActiveDevice", BluetoothDevice.class, int.class);
            ok = Boolean.TRUE.equals(set.invoke(ad, car, 0 /* ACTIVE_DEVICE_AUDIO */));
            if (!ok) return "ERR Android ha rifiutato di riattivare " + car.getName() + " (collegati: " + seen + ")";
            for (int i = 0; i < 30; i++) {
                Thread.sleep(100);
                AudioDeviceInfo d = a2dpOut(am);
                if (d != null) return "OK auto riattivata: " + car.getName() + " è di nuovo uscita audio";
            }
            return "OK richiesta accettata per " + car.getName() + ", ma l'uscita audio Bluetooth non è ancora comparsa";
        }
    }

    private static Object mediaStrategy() throws Exception {
        Class<?> sc = Class.forName("android.media.audiopolicy.AudioProductStrategy");
        java.util.List<?> l = (java.util.List<?>) sc.getMethod("getAudioProductStrategies").invoke(null);
        AudioAttributes media = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
        Method sup = sc.getMethod("supportsAudioAttributes", AudioAttributes.class);
        for (Object o : l) if (Boolean.TRUE.equals(sup.invoke(o, media))) return o;
        return null;
    }

    /** Preferred device for the media strategy = A2DP. Apps that ask for a device explicitly (our sub copy) still get theirs. */
    static String preferBt() throws Exception {
        synchronized (routeLock) {
            AudioManager am = audio();
            AudioDeviceInfo bt = a2dpOut(am);
            if (bt == null) return "ERR l'auto non è un'uscita audio adesso";
            Object strat = mediaStrategy();
            if (strat == null) return "ERR strategia media non trovata";
            Class<?> adaCls = Class.forName("android.media.AudioDeviceAttributes");
            Object ada = adaCls.getConstructor(AudioDeviceInfo.class).newInstance(bt);
            Class<?> sc = Class.forName("android.media.audiopolicy.AudioProductStrategy");
            Method m = AudioManager.class.getMethod("setPreferredDeviceForStrategy", sc, adaCls);
            boolean ok = Boolean.TRUE.equals(m.invoke(am, strat, ada));
            if (!ok) return "ERR Android ha rifiutato la preferenza";
            prefStrategy = strat;
            return "OK musica preferita su " + bt.getProductName();
        }
    }

    static String restore() throws Exception {
        synchronized (routeLock) {
            Object strat = prefStrategy;
            if (strat == null) return "OK niente da ripristinare";
            Class<?> sc = Class.forName("android.media.audiopolicy.AudioProductStrategy");
            Method m = AudioManager.class.getMethod("removePreferredDeviceForStrategy", sc);
            m.invoke(audio(), strat);
            prefStrategy = null;
            return "OK preferenza tolta";
        }
    }

    static final int HQ_RATE = 48000;

    private static void capture(Socket s, OutputStream out, boolean hq) throws Exception {
        // 1.26: real-time audio priority for the capture thread (runs on the "client" thread)
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        // only one capture at a time: a new client replaces the old one
        Socket old = activeCapture;
        if (old != null) try { old.close(); } catch (Exception ignored) {}
        synchronized (captureLock) {
            activeCapture = s;
            Object[] policyHolder = new Object[1];
            AudioRecord rec = null;
            try {
                rec = createRecord(policyHolder, hq);
                rec.startRecording();
                out.write((hq ? "OK " + HQ_RATE + " 2\n" : "OK " + RATE + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                log(hq ? "cattura HQ (originale deviato) avviata" : "cattura privilegiata avviata");
                byte[] buf = new byte[hq ? HQ_RATE / 100 * 4 : RATE / 100 * 2]; // 10 ms
                while (!s.isClosed()) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n < 0) throw new IllegalStateException("AudioRecord.read " + n);
                    if (n > 0) out.write(buf, 0, n);
                }
            } catch (Throwable t) {
                log("cattura terminata: " + t);
                try { out.write(("ERR " + t + "\n").getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
            } finally {
                if (rec != null) try { rec.release(); } catch (Exception ignored) {}
                if (policyHolder[0] != null) unregister(policyHolder[0]);
                try { s.close(); } catch (Exception ignored) {}
                if (activeCapture == s) activeCapture = null;
            }
        }
    }

    private static AudioRecord createRecord(Object[] policyHolder, boolean hq) throws Exception {
        Class<?> ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBCls = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object rb = ruleBCls.getConstructor().newInstance();
        ruleBCls.getMethod("setTargetMixRole", int.class).invoke(rb, ruleCls.getField("MIX_ROLE_PLAYERS").getInt(null));
        int matchUsage = ruleCls.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
        Method addMixRule = ruleBCls.getMethod("addMixRule", int.class, Object.class);
        int[] usages = {AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN};
        for (int u : usages) addMixRule.invoke(rb, matchUsage, new AudioAttributes.Builder().setUsage(u).build());
        if (excludeUid > 0) {
            try {
                int matchUid = ruleCls.getField("RULE_MATCH_UID").getInt(null);
                ruleBCls.getMethod("excludeMixRule", int.class, Object.class).invoke(rb, matchUid, Integer.valueOf(excludeUid));
            } catch (Throwable t) {
                log("excludeRule uid non applicata: " + t);
            }
        }
        // Spotify (native renderer) uses ALLOW_CAPTURE_BY_SYSTEM: only a privileged mix can see it
        // (HQ loopback-only mixes are not restricted by capture policy, and must not be privileged to allow 48 kHz stereo)
        if (!hq) ruleBCls.getMethod("allowPrivilegedPlaybackCapture", boolean.class).invoke(rb, true);
        Object rule = ruleBCls.getMethod("build").invoke(rb);

        Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBCls = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mb = mixBCls.getConstructor(ruleCls).newInstance(rule);
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(hq ? HQ_RATE : RATE)
                .setChannelMask(hq ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO)   // privileged capture: max 16 kHz, 1 channel
                .build();
        mixBCls.getMethod("setFormat", AudioFormat.class).invoke(mb, fmt);
        mixBCls.getMethod("setRouteFlags", int.class).invoke(mb, mixCls.getField(hq ? "ROUTE_FLAG_LOOP_BACK" : "ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null));
        Object mix = mixBCls.getMethod("build").invoke(mb);

        Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> polBCls = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object pb = polBCls.getConstructor(Context.class).newInstance(FakeContext.get());
        polBCls.getMethod("addMix", mixCls).invoke(pb, mix);
        Object policy = polBCls.getMethod("build").invoke(pb);
        Method reg = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", polCls);
        reg.setAccessible(true);
        int res = (int) reg.invoke(null, policy);
        if (res != 0) throw new IllegalStateException("registerAudioPolicy = " + res + " (permesso negato?)");
        policyHolder[0] = policy;
        AudioRecord r = (AudioRecord) polCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, mix);
        if (r == null) throw new IllegalStateException("createAudioRecordSink = null");
        if (r.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord non inizializzato");
        return r;
    }

    private static void unregister(Object policy) {
        try {
            Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
            Method m = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", polCls);
            m.setAccessible(true);
            m.invoke(null, policy);
        } catch (Throwable t) {
            log("unregister: " + t);
        }
    }
}
