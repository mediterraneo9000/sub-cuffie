package com.alessandro.subcuffie;

import android.os.SystemClock;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/**
 * 1.19: Wi-Fi output to the Mate 10 Pro running "Sub Ricevitore".
 *
 * Discovery: the receiver sends the UDP beacon "SUBW_HELLO:<audio port>" about every second to the control port
 * 45811 (to the DHCP gateway = the hotspot host, to the subnet broadcast and to 255.255.255.255). This class is the
 * ONLY owner of UDP 45811 in the app process (the engine process never touches it): one socket, bound with
 * SO_REUSEADDR, shared by the UI (while the app is visible and Wi-Fi is selected) and by the capture service.
 * Every beacon is answered with "SUBW_ACK" to its sender, and the sender address becomes the discovered Mate 10.
 *
 * 1.20: shared clock. The receiver sends 16-byte SYNC_REQ on the same control port:
 *   "SUBC" | type uint32 BE = 1 | t1SlaveNs int64 BE
 * answered at once with 24-byte SYNC_RESP:
 *   "SUBC" | type uint32 BE = 2 | t1SlaveNs (echo) | t2MasterNs int64 BE (elapsedRealtimeNanos when received)
 *
 * Audio 1.20: "SUB2" packets to the receiver's audio port (45812 unless the beacon says otherwise):
 *   24-byte header: "SUB2" | seq uint32 BE | sampleRate uint32 BE | channels uint16 BE | flags uint16 BE
 *                   | playAtMasterNs int64 BE (elapsedRealtimeNanos on this phone when the packet must be heard)
 *   followed by 5 ms of PCM: 240 stereo frames, 16-bit signed little endian = 960 bytes (984 bytes total).
 * playAtMasterNs = streamStart + seq * 5 ms + WIFI_BUFFER_NS, on a continuous 5 ms sample clock, so the timestamps
 * are free of the jitter of the capture reads.
 */
final class WifiLink {
    static final int CTRL_PORT = 45811;
    static final int AUDIO_PORT = 45812;
    static final int PACKET_FRAMES = 240;          // 5 ms at 48 kHz
    static final int HEADER = 24;
    static final long WIFI_BUFFER_NS = 5_000_000_000L;   // 1.22: the receiver plays each packet 5 s after capture (was 2 s in 1.20/1.21)
    static final long PACKET_NS = 5_000_000L;
    static final String HELLO = "SUBW_HELLO:";
    static final String ACK = "SUBW_ACK";
    private static final long SEEN_MS = 5000;      // a Mate 10 is "found" while its last beacon is younger than this

    private static final Object lock = new Object();
    private static DatagramSocket sock;
    private static Thread rx;
    private static boolean wantUi, wantSvc;
    private static volatile InetAddress peer;
    private static volatile int peerPort = AUDIO_PORT;
    private static volatile long peerSeen;
    private static volatile String bindError = "";
    private static volatile long beacons;
    static volatile long syncReqs;

    private static volatile int seq;
    private static final short[] pend = new short[PACKET_FRAMES * 2];
    private static int pendFrames;
    private static final byte[] pkt = new byte[HEADER + PACKET_FRAMES * 4];
    static volatile long sent, sendErrors;

    // 1.20 sample clock of the stream
    private static long streamStartNs;
    private static boolean clockInit;
    private static long lastPktSeq;
    static volatile long resyncs;

    private WifiLink() {}

    // ---------------- socket ownership ----------------

    static void uiWant(boolean on) { synchronized (lock) { wantUi = on; update(); } }

    static void svcWant(boolean on) { synchronized (lock) { wantSvc = on; update(); } }

    private static void update() {
        boolean want = wantUi || wantSvc;
        if (want && sock == null) open();
        else if (!want && sock != null) close();
    }

    private static void open() {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), CTRL_PORT));
            s.setSoTimeout(1000);
            sock = s;
            bindError = "";
            final DatagramSocket fs = s;
            rx = new Thread(() -> receive(fs), "wifi-beacon");
            rx.setDaemon(true);
            rx.start();
        } catch (Throwable t) {
            bindError = String.valueOf(t.getMessage() != null ? t.getMessage() : t);
            if (s != null) try { s.close(); } catch (Exception ignored) {}
            sock = null;
            Log.w("SubCuffie", "Wi-Fi: porta " + CTRL_PORT + " non disponibile: " + t);
        }
    }

    private static void close() {
        DatagramSocket s = sock;
        sock = null;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
        rx = null;
    }

    static int u32(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }

    static long u64(byte[] b, int o) {
        return ((long) u32(b, o) << 32) | (u32(b, o + 4) & 0xffffffffL);
    }

    static void put32(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24); b[o + 1] = (byte) (v >>> 16); b[o + 2] = (byte) (v >>> 8); b[o + 3] = (byte) v;
    }

    static void put64(byte[] b, int o, long v) {
        put32(b, o, (int) (v >>> 32));
        put32(b, o + 4, (int) v);
    }

    private static boolean isSyncReq(byte[] b, int off, int len) {
        return len >= 16 && b[off] == 'S' && b[off + 1] == 'U' && b[off + 2] == 'B' && b[off + 3] == 'C' && u32(b, off + 4) == 1;
    }

    private static void receive(DatagramSocket s) {
        byte[] buf = new byte[256];
        byte[] ack = ACK.getBytes(StandardCharsets.US_ASCII);
        byte[] resp = new byte[24];
        resp[0] = 'S'; resp[1] = 'U'; resp[2] = 'B'; resp[3] = 'C';
        put32(resp, 4, 2);
        while (!s.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                long t2 = SystemClock.elapsedRealtimeNanos();
                if (isSyncReq(buf, p.getOffset(), p.getLength())) {
                    // 1.20: clock ping from Sub Ricevitore 1.4
                    put64(resp, 8, u64(buf, p.getOffset() + 8));
                    put64(resp, 16, t2);
                    s.send(new DatagramPacket(resp, resp.length, p.getAddress(), p.getPort()));
                    syncReqs++;
                    continue;
                }
                String m = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.US_ASCII).trim();
                if (!m.startsWith(HELLO) || !(p.getAddress() instanceof Inet4Address)) continue;
                int port = AUDIO_PORT;
                try { port = Integer.parseInt(m.substring(HELLO.length()).trim()); } catch (Exception ignored) {}
                if (port <= 0 || port > 65535) port = AUDIO_PORT;
                peer = p.getAddress();
                peerPort = port;
                peerSeen = SystemClock.elapsedRealtime();
                beacons++;
                s.send(new DatagramPacket(ack, ack.length, p.getAddress(), p.getPort()));
            } catch (java.net.SocketTimeoutException ignored) {
            } catch (SocketException e) {
                if (s.isClosed()) return;
            } catch (Throwable t) {
                if (s.isClosed()) return;
            }
        }
    }

    /** Makes sure the listener runs (retries a failed bind, e.g. if another app briefly held the port). */
    static void ensureOpen() {
        synchronized (lock) {
            if ((wantUi || wantSvc) && sock == null) open();
        }
    }

    static boolean listening() { return sock != null; }

    static String bindError() { return bindError; }

    /** IP of the Mate 10 seen recently, or null. */
    static InetAddress discovered() {
        InetAddress p = peer;
        if (p == null) return null;
        return SystemClock.elapsedRealtime() - peerSeen <= SEEN_MS ? p : null;
    }

    /** Destination for the audio: manual IP if valid, else the discovered Mate 10 (kept even if beacons pause). */
    static InetAddress target() {
        String man = Live.wifiIp == null ? "" : Live.wifiIp.trim();
        if (!man.isEmpty()) {
            InetAddress a = parseIp(man);
            if (a != null) return a;
        }
        return peer;
    }

    static int targetPort() {
        String man = Live.wifiIp == null ? "" : Live.wifiIp.trim();
        if (!man.isEmpty() && parseIp(man) != null) return AUDIO_PORT;
        return peerPort;
    }

    static boolean manual() {
        String man = Live.wifiIp == null ? "" : Live.wifiIp.trim();
        return !man.isEmpty() && parseIp(man) != null;
    }

    static InetAddress parseIp(String s) {
        if (s == null) return null;
        String[] q = s.trim().split("\\.", -1);
        if (q.length != 4) return null;
        byte[] b = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (q[i].isEmpty() || q[i].length() > 3) return null;
            int v = 0;
            for (int k = 0; k < q[i].length(); k++) {
                char c = q[i].charAt(k);
                if (c < '0' || c > '9') return null;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return null;
            b[i] = (byte) v;
        }
        try { return InetAddress.getByAddress(b); } catch (Exception e) { return null; }
    }

    static String statusText() {
        StringBuilder sb = new StringBuilder();
        InetAddress d = discovered();
        if (d != null) sb.append("Mate 10 trovato: ").append(d.getHostAddress());
        else if (peer != null) sb.append("Mate 10 visto prima: ").append(peer.getHostAddress()).append(" (nessun segnale da 5 s)");
        else sb.append("Mate 10 non ancora trovato (apri «Sub Ricevitore» sul Mate 10, sulla stessa rete Wi-Fi/hotspot)");
        if (manual()) sb.append("\nIP manuale: ").append(Live.wifiIp.trim());
        else if (Live.wifiIp != null && !Live.wifiIp.trim().isEmpty()) sb.append("\nIP manuale non valido: ").append(Live.wifiIp.trim());
        if (!listening()) sb.append("\nAscolto ricerca Mate 10 non attivo").append(bindError.isEmpty() ? "" : ": " + bindError);
        if (syncReqs > 0) sb.append("\nClock condiviso: ").append(syncReqs).append(" richieste dal Mate 10");
        return sb.toString();
    }

    // ---------------- audio sender (capture thread only) ----------------

    static void resetStream() {
        pendFrames = 0;
        clockInit = false;
    }

    /** Queues interleaved stereo samples of the sub copy; sends one packet every 240 frames. */
    static void send(short[] s, int off, int len, int rate) {
        int frames = len / 2;
        int i = 0;
        while (i < frames) {
            int take = Math.min(PACKET_FRAMES - pendFrames, frames - i);
            System.arraycopy(s, off + i * 2, pend, pendFrames * 2, take * 2);
            pendFrames += take;
            i += take;
            if (pendFrames == PACKET_FRAMES) {
                sendPacket(rate);
                pendFrames = 0;
            }
        }
    }

    // 1.25: smooth PLL state
    private static long pllNs;          // grid time of the last packet
    private static long lastPktNowNs;   // real clock at the last packet
    static volatile long pllSlewUs;     // total slew applied (diagnostic)

    /**
     * 1.25: time on the master clock at which packet {@code sq} is complete (its last sample captured, roughly).
     * Sample-count clock: each packet advances the grid by exactly 5 ms (240 frames at 48 kHz). The grid is set to
     * the real clock only at stream start, or after a real pause (no packet for > 1 s) or a jump > 2 s.
     * Otherwise it is pulled toward the real clock by at most 50 us per packet (10 ms/s): a 60-150 ms hiccup never
     * moves the play time abruptly (no false re-anchors on the Mate 10), while crystal drift is absorbed slowly.
     */
    static long packetClockNs(int sq, long nowNs) {
        boolean start = !clockInit;
        boolean pause = !start && nowNs - lastPktNowNs > 1_000_000_000L;
        long next = pllNs + PACKET_NS;
        boolean jump = !start && Math.abs(nowNs - next) > 2_000_000_000L;
        lastPktSeq = sq;
        lastPktNowNs = nowNs;
        if (start || pause || jump) {
            clockInit = true;
            pllNs = nowNs;
            streamStartNs = nowNs - (long) sq * PACKET_NS;
            if (!start) resyncs++;
            return pllNs;
        }
        long err = nowNs - next;
        long pull = err / 200;
        if (pull > 50_000L) pull = 50_000L;
        if (pull < -50_000L) pull = -50_000L;
        pllNs = next + pull;
        pllSlewUs += pull / 1000;
        return pllNs;
    }

    /**
     * 1.25: captured audio was discarded before being sent (backlog > 400 ms). Both copies lose the same audio, but the
     * packet grid would fall behind the real clock by that amount; advance it so the Mate 10 timing does not shift.
     */
    static void noteDroppedNs(long ns) {
        if (clockInit && ns > 0) pllNs += ns;
    }

    static long playAtNs(int sq, long nowNs) {
        return packetClockNs(sq, nowNs) + WIFI_BUFFER_NS;
    }

    private static void sendPacket(int rate) {
        int sq = seq++;
        long playAt = playAtNs(sq, SystemClock.elapsedRealtimeNanos());
        DatagramSocket s = sock;
        InetAddress dst = target();
        if (s == null || dst == null) return;
        pkt[0] = 'S'; pkt[1] = 'U'; pkt[2] = 'B'; pkt[3] = '2';
        put32(pkt, 4, sq);
        put32(pkt, 8, rate);
        pkt[12] = 0; pkt[13] = 2;
        pkt[14] = 0; pkt[15] = 0;
        put64(pkt, 16, playAt);
        for (int i = 0; i < PACKET_FRAMES * 2; i++) {
            short v = pend[i];
            pkt[HEADER + 2 * i] = (byte) v;
            pkt[HEADER + 2 * i + 1] = (byte) (v >> 8);
        }
        try {
            s.send(new DatagramPacket(pkt, pkt.length, dst, targetPort()));
            sent++;
        } catch (Throwable t) {
            sendErrors++;
        }
    }
}
