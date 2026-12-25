package com.alessandro.subcuffie;

import android.content.Context;
import android.os.SystemClock;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 1.34: lightweight CSV telemetry log in getFilesDir()/subcuffie-debug.csv.
 * Callers (also the audio thread) only offer() a tiny event object to a bounded queue: never blocks, never does I/O.
 * A low-priority daemon thread formats and writes the rows, and adds one TICK per second while playback runs.
 * Size cap: when the file passes 2 MB it is moved to .prev and a fresh file with the header is started.
 */
final class DebugLogger {
    static final String FILE = "subcuffie-debug.csv";
    static final long MAX_BYTES = 2L * 1024 * 1024;
    static final String HEADER = "ts_iso,uptime_ms,event,running,delay_ms,calibrated_diff_ms,master_vol_pct,car_dev,sub_dev,"
            + "car_out_ms,sub_out_ms,diff_ms,comp_ms,car_underrun,sub_underrun,scarti,car_ts_frames,car_ts_ns,"
            + "sub_ts_frames,sub_ts_ns,car_written_frames,sub_written_frames,st,sub_muted,aa_mode,in_rms,note";

    private static final class Ev { final String name, note; final long wall, up;
        Ev(String n, String t) { name = n; note = t; wall = System.currentTimeMillis(); up = SystemClock.elapsedRealtime(); } }
    private static final Ev CLEAR = new Ev("__CLEAR", "");

    private static final ArrayBlockingQueue<Ev> q = new ArrayBlockingQueue<>(256);
    private static volatile File file;
    private static Thread worker;
    private static volatile long rows = 0;

    private DebugLogger() {}

    static synchronized void init(Context ctx) {
        if (worker != null) return;
        file = new File(ctx.getApplicationContext().getFilesDir(), FILE);
        worker = new Thread(DebugLogger::run, "sub-debuglog");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    static File file(Context ctx) { return new File(ctx.getApplicationContext().getFilesDir(), FILE); }

    /** Non-blocking: drops the event if the queue is full. */
    static void event(String name, String note) {
        if (worker == null) return;
        q.offer(new Ev(name, note == null ? "" : note));
    }

    static void clear() { if (worker != null) q.offer(CLEAR); }

    static long rowCount() { return rows; }

    // ---------------- worker ----------------
    private static BufferedWriter w;
    private static final SimpleDateFormat ISO = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
    private static int lastDelay = Integer.MIN_VALUE, lastSubUr = -1, lastCarUr = -1;

    private static void run() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) {}
        open(false);
        long nextTick = SystemClock.elapsedRealtime() + 1000;
        while (true) {
            try {
                long wait = Math.max(1, nextTick - SystemClock.elapsedRealtime());
                Ev e = q.poll(wait, TimeUnit.MILLISECONDS);
                if (e == CLEAR) { open(true); continue; }
                if (e != null) { row(e.name, e.note, e.wall, e.up); flush(); }
                long now = SystemClock.elapsedRealtime();
                if (now >= nextTick) {
                    nextTick = now + 1000;
                    tick();
                }
            } catch (Throwable t) {
                SystemClock.sleep(1000);
            }
        }
    }

    private static void tick() {
        int d = Live.delayMs;
        if (lastDelay != Integer.MIN_VALUE && d != lastDelay)
            row("DELAY", lastDelay + " -> " + d + " ms", System.currentTimeMillis(), SystemClock.elapsedRealtime());
        lastDelay = d;
        if (!Live.running) { lastSubUr = -1; lastCarUr = -1; flush(); return; }
        int su = Live.underruns, cu = Live.carUnderruns;
        if ((lastSubUr >= 0 && su > lastSubUr) || (lastCarUr >= 0 && cu > lastCarUr)) {
            row("UNDERRUN_JUMP", "sub +" + Math.max(0, su - lastSubUr) + " auto +" + Math.max(0, cu - lastCarUr),
                    System.currentTimeMillis(), SystemClock.elapsedRealtime());
        }
        lastSubUr = su; lastCarUr = cu;
        row("TICK", "", System.currentTimeMillis(), SystemClock.elapsedRealtime());
        flush();
    }

    private static String q(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0) return s;
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    private static void row(String ev, String note, long wall, long up) {
        if (w == null) open(false);
        if (w == null) return;
        int co = Live.carOutMs, so = Live.subOutMs;
        int cal = Live.calibratedDiffMs;
        StringBuilder b = new StringBuilder(220);
        b.append(ISO.format(new Date(wall))).append(',').append(up).append(',').append(ev).append(',')
                .append(Live.running ? 1 : 0).append(',').append(Live.delayMs).append(',')
                .append(cal == Integer.MIN_VALUE ? "" : String.valueOf(cal)).append(',').append(Live.masterVolPct).append(',')
                .append(q(Live.carRouted)).append(',').append(q(Live.subRouted)).append(',')
                .append(co).append(',').append(so).append(',').append(co >= 0 && so >= 0 ? String.valueOf(co - so) : "").append(',')
                .append(Live.compMs).append(',').append(Live.carUnderruns).append(',').append(Live.underruns).append(',')
                .append(Live.drops).append(',').append(Live.carTsFrames).append(',').append(Live.carTsNs).append(',')
                .append(Live.subTsFrames).append(',').append(Live.subTsNs).append(',')
                .append(Live.carWrittenFrames).append(',').append(Live.subWrittenFrames).append(',')
                .append(Live.state).append(',').append(Live.subMuted ? 1 : 0).append(',').append(Live.aaMode ? 1 : 0).append(',')
                .append(Live.running ? Live.inRms : 0).append(',').append(q(note)).append('\n');
        try { w.write(b.toString()); rows++; } catch (Exception e) { close(); }
        if (file != null && file.length() > MAX_BYTES) rotate();
    }

    private static void flush() { if (w != null) try { w.flush(); } catch (Exception e) { close(); } }

    private static void close() { if (w != null) try { w.close(); } catch (Exception ignored) {} w = null; }

    private static void rotate() {
        close();
        File prev = new File(file.getPath() + ".prev");
        prev.delete();
        file.renameTo(prev);
        open(false);
        row("ROTATE", "file precedente > 2 MB spostato in " + prev.getName(), System.currentTimeMillis(), SystemClock.elapsedRealtime());
    }

    private static void open(boolean truncate) {
        close();
        File f = file;
        if (f == null) return;
        try {
            if (!truncate && f.length() > MAX_BYTES) {
                File prev = new File(f.getPath() + ".prev");
                prev.delete();
                f.renameTo(prev);
            }
            boolean fresh = truncate || !f.exists() || f.length() == 0;
            rows = fresh ? 0 : countRows(f);
            w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f, !truncate), StandardCharsets.UTF_8), 8192);
            if (fresh) { w.write(HEADER); w.write('\n'); w.flush(); }
            if (truncate) new File(f.getPath() + ".prev").delete();
        } catch (Exception e) { w = null; }
    }

    private static long countRows(File f) {
        long n = 0;
        try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(f))) {
            int c; while ((c = in.read()) >= 0) if (c == '\n') n++;
        } catch (Exception ignored) {}
        return Math.max(0, n - 1);
    }
}
