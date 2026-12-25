package com.alessandro.subcuffie;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.media.MediaRouter;
import android.os.Build;
import android.os.SystemClock;

import java.util.List;

/** Which device is what, where the original (Spotify) is playing, and our output tracks. */
final class Routes {
    /** Our own tracks are tagged with this content type, so we can tell them apart from Spotify's. */
    static final int OUR_CONTENT = AudioAttributes.CONTENT_TYPE_MOVIE;

    static boolean isWired(int t) {
        return t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || t == AudioDeviceInfo.TYPE_LINE_ANALOG;
    }

    static boolean isUsb(int t) {
        return t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE;
    }

    static boolean isPhones(int t) { return isWired(t) || isUsb(t); }

    static boolean isBt(int t) {
        return t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                || t == AudioDeviceInfo.TYPE_BLE_SPEAKER;
    }

    /** mode 0 auto (USB-C first, then jack), 1 only jack 3,5 mm, 2 only USB-C. */
    static AudioDeviceInfo findPhones(AudioManager am, int mode) {
        AudioDeviceInfo wired = null, usb = null;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (isWired(t) && (wired == null || t != AudioDeviceInfo.TYPE_LINE_ANALOG)) wired = d;
            if (isUsb(t) && (usb == null || t == AudioDeviceInfo.TYPE_USB_HEADSET)) usb = d;
        }
        if (mode == 1) return wired;
        if (mode == 2) return usb;
        return usb != null ? usb : wired;
    }

    static AudioDeviceInfo findBt(AudioManager am) {
        // Only real output ports. GET_DEVICES_ALL (1.6/1.7 fallback) lists the same ports plus inputs, so it can
        // never find a car that is missing here. When a wired/USB headset is plugged in, the Bluetooth app's
        // ActiveDeviceManager sets the A2DP active device to null: the car stays "connected" in Bluetooth
        // settings but is removed from audio outputs, and no AudioTrack.setPreferredDevice can reach it.
        // Only making it active again (engine ROUTE_CAR, or the user picking it in the output switcher) helps.
        return scanBt(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
    }

    private static AudioDeviceInfo scanBt(AudioDeviceInfo[] devices) {
        AudioDeviceInfo best = null;
        if (devices == null) return null;
        for (AudioDeviceInfo d : devices) {
            if (!d.isSink()) continue;
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return d;
            if (isBt(t) && best == null) best = d;
        }
        return best;
    }

    /** Short list of output devices, for the status screen. */
    static String listOutputs(AudioManager am) {
        StringBuilder sb = new StringBuilder();
        try {
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(Devices.label(d));
            }
        } catch (Throwable t) {
            return "non leggibile";
        }
        return sb.length() == 0 ? "nessuna" : sb.toString();
    }

    /** 1.36: full output list with type ids, for the CSV START row. */
    static String listOutputsFull(AudioManager am) {
        StringBuilder sb = new StringBuilder("uscite: ");
        try {
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                sb.append(Devices.label(d)).append(" [type ").append(d.getType()).append(" id ").append(d.getId()).append("]; ");
            }
        } catch (Throwable t) { sb.append("non leggibili"); }
        return sb.toString();
    }

    /** 1.36: Android Auto detection. Returns the reason, or "" when not detected. */
    static String aaDetect(android.content.Context c, AudioManager am) {
        StringBuilder why = new StringBuilder();
        try {
            android.app.UiModeManager um = (android.app.UiModeManager) c.getSystemService(android.content.Context.UI_MODE_SERVICE);
            if (um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_CAR) why.append("UI_MODE_CAR ");
        } catch (Throwable ignored) {}
        if (Live.aaConnected) why.append("schermo AA ");
        try {
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                if (d.getType() == AudioDeviceInfo.TYPE_BUS) { why.append("uscita BUS "); break; }
        } catch (Throwable ignored) {}
        // 1.37: MIUI non segnala UI_MODE_CAR: Android Auto apre un proprio remote submix (2+ uscite REMOTE_SUBMIX)
        try {
            int rs = 0;
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                if (d.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) rs++;
            if (rs >= 2) why.append("remote submix x").append(rs).append(' ');
        } catch (Throwable ignored) {}
        try {
            AudioDeviceInfo o = fromPlaybackConfigs(am);
            if (o != null && o.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) why.append("musica su remote submix ");
        } catch (Throwable ignored) {}
        return why.toString().trim();
    }

    static String describe(AudioDeviceInfo d) {
        return d == null ? "nessuno" : Devices.label(d);
    }

    // ---- where is the original playing? ----
    private static long lastProbe = 0;
    private static AudioDeviceInfo probed = null;

    /** Device of another app's active media player (Android 13+ API), or null if not visible. */
    static AudioDeviceInfo fromPlaybackConfigs(AudioManager am) {
        if (Build.VERSION.SDK_INT < 33) return null;
        try {
            List<AudioPlaybackConfiguration> l = am.getActivePlaybackConfigurations();
            AudioDeviceInfo any = null;
            for (AudioPlaybackConfiguration c : l) {
                AudioAttributes a = c.getAudioAttributes();
                int u = a.getUsage();
                if (u != AudioAttributes.USAGE_MEDIA && u != AudioAttributes.USAGE_GAME && u != AudioAttributes.USAGE_UNKNOWN) continue;
                if (a.getContentType() == OUR_CONTENT) continue;
                AudioDeviceInfo d = c.getAudioDeviceInfo();
                if (d == null) continue;
                if (isActive(c)) return d;
                if (any == null) any = d;
            }
            return any;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isActive(AudioPlaybackConfiguration c) {
        try {
            Object o = AudioPlaybackConfiguration.class.getMethod("isActive").invoke(c);
            return o instanceof Boolean && (Boolean) o;
        } catch (Throwable t) {
            return true;
        }
    }

    /** Fallback: a short silent media track with default routing tells where media goes now (at most every 5 s). */
    static AudioDeviceInfo probeDefault(int rate) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastProbe < 5000) return probed;
        lastProbe = now;
        AudioTrack t = null;
        try {
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(OUR_CONTENT).setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            short[] z = new short[rate / 50 * 2];
            t.play();
            for (int i = 0; i < 8; i++) {
                t.write(z, 0, z.length);
                AudioDeviceInfo d = t.getRoutedDevice();
                if (d != null && i >= 2) { probed = d; break; }
            }
        } catch (Throwable e) {
            probed = null;
        } finally {
            if (t != null) try { t.release(); } catch (Exception ignored) {}
        }
        return probed;
    }

    /** Asks Android to put media back on Bluetooth (legacy MediaRouter route selection). Best effort. */
    static String forceBluetooth(Context c) {
        try {
            MediaRouter mr = (MediaRouter) c.getSystemService(Context.MEDIA_ROUTER_SERVICE);
            for (int i = 0; i < mr.getRouteCount(); i++) {
                MediaRouter.RouteInfo r = mr.getRouteAt(i);
                if ((r.getSupportedTypes() & MediaRouter.ROUTE_TYPE_LIVE_AUDIO) != 0
                        && r.getDeviceType() == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH) {
                    mr.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, r);
                    return "Richiesto ad Android di spostare la musica su: " + r.getName(c);
                }
            }
            return "Nessun percorso Bluetooth trovato: l'auto è collegata in Bluetooth?";
        } catch (Throwable t) {
            return "Non riuscito: " + t.getMessage();
        }
    }

    /** Name of the Bluetooth audio route MediaRouter knows about (even if it is not an audio output now), or "nessuno". */
    static String mediaRouterBt(Context c) {
        try {
            MediaRouter mr = (MediaRouter) c.getSystemService(Context.MEDIA_ROUTER_SERVICE);
            for (int i = 0; i < mr.getRouteCount(); i++) {
                MediaRouter.RouteInfo r = mr.getRouteAt(i);
                if ((r.getSupportedTypes() & MediaRouter.ROUTE_TYPE_LIVE_AUDIO) != 0
                        && r.getDeviceType() == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH)
                    return String.valueOf(r.getName(c));
            }
            return "nessuno";
        } catch (Throwable t) {
            return "non leggibile";
        }
    }

    /** Output track for one copy: tagged, not capturable, routed to dev, small effective buffer. */
    static AudioTrack track(int rate, int usage, AudioDeviceInfo dev, boolean lowLatency) {
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(OUR_CONTENT)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build();
        AudioFormat f = new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) min = rate / 50 * 4;
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(aa)
                .setAudioFormat(f)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(lowLatency ? Math.max(min, rate / 10 * 4)   // 1.37: AA, capacity ~100 ms
                        : Math.max(min * 2, rate * 4 / 4)); // capacity up to ~250 ms
        if (lowLatency) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        AudioTrack t = b.build();
        if (dev != null && !t.setPreferredDevice(dev))
            Live.note = "Android ha rifiutato l'uscita " + describe(dev) + " per una copia.";
        t.play();
        return t;
    }

    private Routes() {}
}
