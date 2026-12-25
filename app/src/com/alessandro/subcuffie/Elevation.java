package com.alessandro.subcuffie;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Process;
import android.provider.Settings;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.muntashirakon.adb.AdbPairingRequiredException;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;

/** Built-in wireless-debugging elevation: pair once, then connect to the local adbd and start the shell-uid engine. */
final class Elevation {
    static final String ENGINE_CLASS = "com.alessandro.subcuffie.engine.Engine";
    static final String LOG = "/data/local/tmp/subcuffie-engine.log";

    static boolean isPaired(Context c) {
        return Prefs.raw(c).getBoolean("adbPaired", false);
    }

    /** mDNS discovery of the local adbd service ("_adb-tls-pairing" or "_adb-tls-connect"). */
    static int discover(Context c, String type, long timeoutMs, AtomicReference<InetAddress> host) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger port = new AtomicInteger(-1);
        AdbMdns m = new AdbMdns(c, type, (addr, p) -> {
            if (p > 0) {
                port.set(p);
                if (host != null) host.set(addr);
                latch.countDown();
            }
        });
        try {
            m.start();
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            try { m.stop(); } catch (Exception ignored) {}
        }
        return port.get();
    }


    static void step(String s) { Live.engineStep = s; }

    /** 1.35: mDNS with retries (fresh NsdManager listener each time, clean teardown + short pause between tries). */
    static int discoverRetry(Context c, String type, long[] timeouts, AtomicReference<InetAddress> host, String what) {
        for (int i = 0; i < timeouts.length; i++) {
            step("Ricerca " + what + "… (tentativo " + (i + 1) + "/" + timeouts.length + ")");
            int p = discover(c, type, timeouts[i], host);
            if (p > 0) return p;
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
        }
        return -1;
    }

    static String wifiState(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (nc == null) return "nessuna rete";
            return nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "connesso" : "NON connesso (rete attiva non Wi-Fi)";
        } catch (Throwable t) { return "?"; }
    }

    static String adbWifiState(Context c) {
        try {
            int v = Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", -1);
            return v == 1 ? "ON" : v == 0 ? "OFF" : "?";
        } catch (Throwable t) { return "?"; }
    }

    /** 1.35 fallback: system property with the TLS connect port (readable on some ROMs). */
    static int propPort() {
        try {
            java.lang.Process pr = Runtime.getRuntime().exec(new String[]{"getprop", "service.adb.tls.port"});
            String s = readAll(pr.getInputStream(), 1500);
            int p = Integer.parseInt(s.trim());
            return p > 0 && p < 65536 ? p : -1;
        } catch (Throwable t) { return -1; }
    }

    /** 1.35 fallback: adbd listens on all interfaces; scan loopback 30000-49999 for open TCP ports (refused = instant). */
    static List<Integer> scanLoopback() {
        List<Integer> open = Collections.synchronizedList(new ArrayList<>());
        ExecutorService ex = Executors.newFixedThreadPool(48);
        for (int b = 30000; b < 50000; b += 250) {
            final int base = b;
            ex.execute(() -> {
                for (int p = base; p < base + 250; p++) {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress("127.0.0.1", p), 120);
                        open.add(p);
                    } catch (Exception ignored) {}
                }
            });
        }
        ex.shutdown();
        try { ex.awaitTermination(25, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        ex.shutdownNow();
        List<Integer> r = new ArrayList<>(open);
        Collections.sort(r);
        return r;
    }

    /** Pair with the code shown in Settings > Debug wireless > "Associa dispositivo con codice". port <= 0: discover it. */
    static String pair(Context c, String code, int port) {
        try {
            AdbManager mgr = AdbManager.get(c);
            AtomicReference<InetAddress> host = new AtomicReference<>();
            if (port <= 0) port = discoverRetry(c, AdbMdns.SERVICE_TYPE_TLS_PAIRING, new long[]{6000, 8000}, host, "finestra di associazione");
            step("Associazione in corso…");
            if (port <= 0) return "✘ Non trovo la finestra di associazione. Tieni aperta «Associa dispositivo con codice di associazione» e riprova, oppure scrivi anche la porta (es. 37123 482910).";
            boolean ok;
            try {
                ok = mgr.pair("127.0.0.1", port, code.trim());
            } catch (Exception first) {
                if (host.get() == null) throw first;
                ok = mgr.pair(host.get().getHostAddress(), port, code.trim());
            }
            if (!ok) return "✘ Associazione rifiutata: controlla il codice (cambia ogni volta che riapri la finestra).";
            Prefs.raw(c).edit().putBoolean("adbPaired", true).apply();
            return "✔ Associato. Ora torna nell'app e premi «Avvia motore».";
        } catch (Throwable t) {
            return "✘ Associazione non riuscita: " + t.getMessage();
        }
    }

    static String readAll(InputStream in, long timeoutMs) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        Thread t = new Thread(() -> {
            byte[] b = new byte[4096];
            int n;
            try {
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            } catch (Exception ignored) {}
        });
        t.start();
        try { t.join(timeoutMs); } catch (InterruptedException ignored) {}
        return new String(bo.toByteArray(), StandardCharsets.UTF_8).trim();
    }

    /** Connects to the local adbd (wireless debugging) and starts the engine detached from the adb session. */
    static String startEngine(Context c) {
        StringBuilder log = new StringBuilder();
        Live.engineBusy = true;
        try {
            String ver = EngineClient.version(c);
            String p = EngineClient.ping(c);
            if (p != null && p.contains(ver)) return "✔ Il motore è già attivo (" + p + ")";
            if (p != null) { EngineClient.quit(c); Thread.sleep(500); log.append("vecchio motore fermato\n"); }

            // if we were granted WRITE_SECURE_SETTINGS earlier, switch wireless debugging on ourselves
            boolean canWrite = c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
            if (canWrite) {
                try {
                    if (Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", 0) == 0) {
                        Settings.Global.putInt(c.getContentResolver(), "adb_wifi_enabled", 1);
                        log.append("Debug wireless attivato dall'app\n");
                        Thread.sleep(2500);
                    }
                } catch (Exception e) {
                    log.append("attivazione automatica non riuscita: ").append(e.getMessage()).append('\n');
                }
            }
            if (!isPaired(c)) return "✘ Prima devi associare l'app (pulsante «Associa»).";
            AtomicReference<InetAddress> host = new AtomicReference<>();
            String wifi = wifiState(c), adbw = adbWifiState(c);
            log.append("Wi-Fi: ").append(wifi).append(" · Debug wireless: ").append(adbw).append('\n');
            List<Integer> cands = new ArrayList<>();
            int port = discoverRetry(c, AdbMdns.SERVICE_TYPE_TLS_CONNECT, new long[]{5000, 8000, 10000}, host, "Debug wireless");
            if (port > 0) { cands.add(port); log.append("mDNS: porta ").append(port).append(host.get() != null ? " su " + host.get().getHostAddress() : "").append('\n'); }
            else {
                log.append("mDNS: nessuna risposta in 3 tentativi (23 s)\n");
                int pp = propPort();
                if (pp > 0) { cands.add(pp); log.append("getprop: porta ").append(pp).append('\n'); }
                step("Ricerca porta Debug wireless (scansione locale)…");
                for (int sp : scanLoopback()) if (!cands.contains(sp)) cands.add(sp);
                log.append("scansione locale: ").append(cands.isEmpty() ? "nessuna porta" : cands.toString()).append('\n');
            }
            if (cands.isEmpty()) return log + "✘ Debug wireless non trovato (Wi-Fi " + wifi + ", Debug wireless " + adbw + ", mDNS scaduto). Spegni e riaccendi «Debug wireless» nelle Opzioni sviluppatore, poi riprova.";
            AdbManager mgr = AdbManager.get(c);
            try {
                boolean ok = false;
                Exception lastEx = null;
                for (int cp : cands) {
                    step("Connessione ADB alla porta " + cp + "…");
                    try {
                        try {
                            ok = mgr.connect("127.0.0.1", cp);
                        } catch (AdbPairingRequiredException pre) {
                            throw pre;
                        } catch (Exception first) {
                            if (host.get() == null || port != cp) throw first;
                            ok = mgr.connect(host.get().getHostAddress(), cp);
                        }
                    } catch (AdbPairingRequiredException pre) {
                        throw pre;
                    } catch (Exception e) { lastEx = e; ok = false; }
                    if (ok) { log.append("connesso alla porta ").append(cp).append('\n'); break; }
                }
                if (!ok) return log + "✘ Connessione ADB rifiutata" + (lastEx != null ? ": " + lastEx.getMessage() : ".");
            } catch (AdbPairingRequiredException e) {
                Prefs.raw(c).edit().putBoolean("adbPaired", false).apply();
                return log + "✘ L'associazione non è più valida: rifai «Associa».";
            }
            step("Avvio motore via ADB…");
            String apk = c.getApplicationInfo().sourceDir;
            int uid = Process.myUid();
            String cmd = "if command -v setsid >/dev/null 2>&1; then S=setsid; else S=nohup; fi; "
                    + "CLASSPATH=" + apk + " $S app_process /system/bin " + ENGINE_CLASS + " "
                    + EngineClient.PORT + " " + EngineClient.token(c) + " " + uid + " " + ver
                    + " </dev/null >" + LOG + " 2>&1 & "
                    + "pm grant " + c.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 && echo GRANT_OK; "
                    + "sleep 1; tail -n 6 " + LOG;
            AdbStream st = mgr.openStream("shell:" + cmd);
            String out = readAll(st.openInputStream(), 8000);
            try { st.close(); } catch (Exception ignored) {}
            try { mgr.disconnect(); } catch (Exception ignored) {}
            log.append(out).append('\n');
            for (int i = 0; i < 20; i++) {
                String pp = EngineClient.ping(c);
                if (pp != null) {
                    Live.engineStatus = "attivo (" + pp + ")";
                    return log + "✔ Motore avviato: " + pp
                            + (out.contains("GRANT_OK") ? "\n(Dal prossimo riavvio l'app può accendere da sola il Debug wireless.)" : "");
                }
                Thread.sleep(250);
            }
            return log + "✘ Il motore non risponde. Vedi il log qui sopra.";
        } catch (Throwable t) {
            return log + "✘ Errore: " + t;
        } finally {
            Live.engineBusy = false;
        }
    }

    private Elevation() {}
}
