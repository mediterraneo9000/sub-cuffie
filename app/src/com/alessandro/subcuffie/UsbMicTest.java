package com.alessandro.subcuffie;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/** 1.41: test microfono USB-C (solo lettura livello, non tocca il motore audio). */
final class UsbMicTest {
    static volatile boolean active = false;
    static volatile String devName = "-";
    static volatile String devices = "";
    static volatile boolean usbFound = false;
    static volatile int rawRms = 0, midRms = 0;
    static volatile long zeroReads = 0;
    static volatile String lastError = "";
    private static AudioRecord rec;
    private static Thread th;

    private UsbMicTest() {}

    static String ratio() {
        int in = Live.inRms;
        if (in < 200) return "-";
        return String.format(java.util.Locale.US, "%.2f", midRms / (float) in);
    }

    private static String tname(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB headset";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB device";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "cuffia cablata";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "mic interno";
            case AudioDeviceInfo.TYPE_TELEPHONY: return "telefonia";
            case AudioDeviceInfo.TYPE_REMOTE_SUBMIX: return "remote submix";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "BT SCO";
            default: return "tipo " + t;
        }
    }

    static synchronized void start(Context ctx) {
        if (active) return;
        lastError = ""; zeroReads = 0; rawRms = 0; midRms = 0; usbFound = false; devName = "-";
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        AudioDeviceInfo target = null;
        StringBuilder sb = new StringBuilder();
        int[] pref = {AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_WIRED_HEADSET};
        try {
            AudioDeviceInfo[] ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            for (AudioDeviceInfo d : ins) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(d.getProductName()).append(" [").append(tname(d.getType())).append("/").append(d.getType()).append("]");
            }
            for (int t : pref) { for (AudioDeviceInfo d : ins) if (d.getType() == t) { target = d; break; } if (target != null) break; }
        } catch (Exception e) { lastError = "getDevices: " + e.getMessage(); }
        devices = sb.toString();
        usbFound = target != null;
        int sr = 48000;
        int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int buf = Math.max(min, 9600) * 2;
        AudioRecord r = null;
        int[] srcs = {MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC};
        for (int s : srcs) {
            try {
                r = new AudioRecord(s, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf);
                if (r.getState() == AudioRecord.STATE_INITIALIZED) break;
                r.release(); r = null;
            } catch (Exception e) { lastError = "AudioRecord: " + e.getMessage(); r = null; }
        }
        if (r == null) { if (lastError.isEmpty()) lastError = "AudioRecord non inizializzato"; DebugLogger.event("MIC_TEST", "ERR " + lastError); return; }
        if (target != null) try { r.setPreferredDevice(target); } catch (Exception ignored) {}
        try { r.startRecording(); } catch (Exception e) { lastError = "startRecording rifiutato: " + e.getMessage(); }
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            if (lastError.isEmpty()) lastError = "startRecording rifiutato (microfono occupato?)";
            r.release();
            DebugLogger.event("MIC_TEST", "ERR " + lastError + " inputs=" + devices);
            return;
        }
        rec = r;
        active = true;
        DebugLogger.event("MIC_TEST", "START usb=" + usbFound + " inputs=" + devices);
        final AudioRecord fr = r;
        th = new Thread(() -> loop(fr), "UsbMicTest");
        th.setDaemon(true);
        th.start();
    }

    private static void loop(AudioRecord r) {
        short[] b = new short[4800]; // 100 ms
        final float a = 0.938f;
        float px = 0, py = 0;
        long lastLog = 0;
        while (active) {
            int n;
            try { n = r.read(b, 0, b.length); } catch (Exception e) { lastError = "read: " + e.getMessage(); break; }
            if (n < 0) { lastError = "read errore " + n; try { Thread.sleep(100); } catch (InterruptedException ie) { break; } continue; }
            if (n == 0) continue;
            double sr = 0, sm = 0; boolean allZero = true;
            for (int i = 0; i < n; i++) {
                float x = b[i];
                if (b[i] != 0) allZero = false;
                float y = a * (py + x - px);
                px = x; py = y;
                sr += x * x; sm += y * y;
            }
            rawRms = (int) Math.sqrt(sr / n);
            midRms = (int) Math.sqrt(sm / n);
            if (allZero) zeroReads++;
            try {
                AudioDeviceInfo d = r.getRoutedDevice();
                if (d != null) devName = d.getProductName() + " [" + tname(d.getType()) + "/" + d.getType() + "]";
            } catch (Exception ignored) {}
            long now = System.currentTimeMillis();
            if (now - lastLog >= 1000) {
                lastLog = now;
                DebugLogger.event("MIC_TEST", "dev=" + devName + " raw=" + rawRms + " mid=" + midRms + " in=" + Live.inRms
                        + " ratio=" + ratio() + " zeros=" + zeroReads + (lastError.isEmpty() ? "" : " err=" + lastError));
            }
        }
    }

    static synchronized void stop() {
        if (!active && rec == null) return;
        active = false;
        try { if (th != null) th.join(300); } catch (InterruptedException ignored) {}
        th = null;
        if (rec != null) { try { rec.stop(); } catch (Exception ignored) {} rec.release(); rec = null; DebugLogger.event("MIC_TEST", "STOP"); }
        rawRms = 0; midRms = 0;
    }
}
