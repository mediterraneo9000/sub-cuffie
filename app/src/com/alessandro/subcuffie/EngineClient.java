package com.alessandro.subcuffie;

import android.content.Context;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/** App side of the local socket to the shell-uid engine (127.0.0.1:PORT, token handshake). */
final class EngineClient {
    static final int PORT = 47812;

    static String token(Context c) {
        String t = Prefs.raw(c).getString("engineToken", null);
        if (t == null) {
            byte[] b = new byte[12];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            t = sb.toString();
            Prefs.raw(c).edit().putString("engineToken", t).apply();
        }
        return t;
    }

    static String version(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName + "-" + BuildStamp.STAMP;
        } catch (Exception e) {
            return "?";
        }
    }

    private static Socket open(Context c, String cmd, int timeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", PORT), timeoutMs);
        s.setTcpNoDelay(true);
        OutputStream o = s.getOutputStream();
        o.write((token(c) + "\n" + cmd + "\n").getBytes(StandardCharsets.UTF_8));
        o.flush();
        return s;
    }

    static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1 && ch != '\n') {
            if (sb.length() > 300) break;
            sb.append((char) ch);
        }
        if (ch == -1 && sb.length() == 0) throw new IOException("motore: connessione chiusa");
        return sb.toString().trim();
    }

    /** "OK <version> uid=2000" or null if the engine is not reachable. */
    static String ping(Context c) {
        try (Socket s = open(c, "PING", 400)) {
            s.setSoTimeout(1500);
            String l = readLine(s.getInputStream());
            return l.startsWith("OK") ? l : null;
        } catch (Exception e) {
            return null;
        }
    }

    static void quit(Context c) {
        try (Socket s = open(c, "QUIT", 400)) {
            s.setSoTimeout(1500);
            readLine(s.getInputStream());
        } catch (Exception ignored) {}
    }

    /**
     * One routing request (ROUTE_CAR / PREFER_BT / RESTORE). Returns the engine's line ("OK ..." / "ERR ..."),
     * "ERR vecchio motore" if an engine older than 1.8 closed the socket, or null if no engine is listening.
     */
    static String request(Context c, String cmd, String arg, int timeoutMs) {
        Socket s;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 400);
        } catch (Exception e) {
            return null;
        }
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(timeoutMs);
            OutputStream o = s.getOutputStream();
            o.write((token(c) + "\n" + cmd + "\n" + (arg == null ? "" : arg.replace('\n', ' ')) + "\n").getBytes(StandardCharsets.UTF_8));
            o.flush();
            String l = readLine(s.getInputStream());
            return l.isEmpty() ? "ERR risposta vuota" : l;
        } catch (IOException e) {
            return "ERR vecchio motore o nessuna risposta (" + e.getMessage() + "): premi «Avvia motore»";
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** Socket streaming 16 kHz mono s16le PCM. */
    static Socket openCapture(Context c) throws IOException { return openCapture(c, false); }

    /** 1.13: hq = 48 kHz stereo, original diverted (not played). Throws "motore senza HQ" on an engine older than 1.13. */
    static Socket openCapture(Context c, boolean hq) throws IOException {
        Socket s = open(c, hq ? "CAPTURE_HQ" : "CAPTURE", 800);
        s.setSoTimeout(5000);
        String l;
        try {
            l = readLine(s.getInputStream());
        } catch (IOException e) {
            s.close();
            if (hq) throw new IOException("motore senza HQ");
            throw e;
        }
        if (hq && l.startsWith("OK") && !l.startsWith("OK 48000 2")) {
            s.close();
            throw new IOException("motore senza HQ");
        }
        if (!l.startsWith("OK")) {
            s.close();
            throw new IOException("motore: " + l);
        }
        s.setSoTimeout(0); // engine death closes the socket (EOF); shutdown closes it from our side
        s.setReceiveBufferSize(hq ? 96000 : 16000);
        return s;
    }

    private EngineClient() {}
}
