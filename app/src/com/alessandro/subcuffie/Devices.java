package com.alessandro.subcuffie;

import android.media.AudioDeviceInfo;
import android.media.AudioManager;

import java.util.ArrayList;
import java.util.List;

final class Devices {
    static boolean isBt(int t) {
        return t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                || t == AudioDeviceInfo.TYPE_BLE_SPEAKER
                || t == AudioDeviceInfo.TYPE_HEARING_AID;
    }

    /** All usable output devices (earpiece / telephony excluded). */
    static List<AudioDeviceInfo> outputs(AudioManager am) {
        List<AudioDeviceInfo> l = new ArrayList<>();
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_TELEPHONY || t == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    || t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
                    || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO      // call channel, not for music
                    || t == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) continue; // Android Auto / cast capture path
            l.add(d);
        }
        return l;
    }

    static String key(AudioDeviceInfo d) {
        return d.getType() + "|" + d.getProductName();
    }

    static int keyType(String key) {
        try {
            return Integer.parseInt(key.substring(0, key.indexOf('|')));
        } catch (Exception e) {
            return -1;
        }
    }

    /** Resolve a saved key to a current device. btDefault: if nothing matches, pick the first Bluetooth output. */
    static AudioDeviceInfo find(AudioManager am, String key, boolean btDefault) {
        List<AudioDeviceInfo> outs = outputs(am);
        if (key != null && !key.isEmpty()) {
            for (AudioDeviceInfo d : outs) if (key(d).equals(key)) return d;
            int kt = keyType(key);
            for (AudioDeviceInfo d : outs) if (d.getType() == kt) return d; // same type, renamed / reconnected
            if (isBt(kt)) btDefault = true;
            else if (!btDefault) return null;
        }
        if (btDefault) {
            for (AudioDeviceInfo d : outs) if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return d;
            for (AudioDeviceInfo d : outs) if (isBt(d.getType())) return d;
        }
        return null;
    }

    /** Speaker target: an exact Bluetooth match by name, otherwise the first A2DP / Bluetooth output;
     *  a saved non-Bluetooth output is used only when no Bluetooth output exists. Never remote submix. */
    static AudioDeviceInfo findSpeaker(AudioManager am, String key) {
        List<AudioDeviceInfo> outs = outputs(am);
        AudioDeviceInfo exact = null;
        if (key != null && !key.isEmpty()) for (AudioDeviceInfo d : outs) if (key(d).equals(key)) exact = d;
        if (exact != null && isBt(exact.getType())) return exact;
        if (key != null && isBt(keyType(key))) {
            String name = key.substring(key.indexOf('|') + 1);
            for (AudioDeviceInfo d : outs) if (isBt(d.getType()) && name.contentEquals(d.getProductName())) return d;
        }
        for (AudioDeviceInfo d : outs) if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return d;
        for (AudioDeviceInfo d : outs) if (isBt(d.getType())) return d;
        return exact;
    }

    static boolean isSubmix(AudioDeviceInfo d) {
        return d != null && d.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX;
    }

    static String typeName(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Altoparlante del telefono";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "Capsula telefono";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "Cuffie con microfono a filo";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "Cuffie a filo";
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "Uscita linea analogica";
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "Uscita linea digitale";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "Bluetooth chiamate (SCO)";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "Bluetooth audio (A2DP)";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_HDMI_ARC: return "HDMI ARC";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB (dispositivo audio)";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB (accessorio)";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB (cuffie)";
            case AudioDeviceInfo.TYPE_DOCK: return "Dock";
            case AudioDeviceInfo.TYPE_FM: return "FM";
            case AudioDeviceInfo.TYPE_TELEPHONY: return "Telefonia";
            case AudioDeviceInfo.TYPE_AUX_LINE: return "Linea AUX";
            case AudioDeviceInfo.TYPE_IP: return "Rete IP";
            case AudioDeviceInfo.TYPE_BUS: return "Bus audio (auto)";
            case AudioDeviceInfo.TYPE_REMOTE_SUBMIX: return "Remote submix (Android Auto / cast)";
            case AudioDeviceInfo.TYPE_HEARING_AID: return "Apparecchio acustico";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE: return "Altoparlante (sicuro)";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "Bluetooth LE cuffie";
            case AudioDeviceInfo.TYPE_BLE_SPEAKER: return "Bluetooth LE cassa";
            case AudioDeviceInfo.TYPE_BLE_BROADCAST: return "Bluetooth LE broadcast";
            default: return "Tipo " + t;
        }
    }

    static String label(AudioDeviceInfo d) {
        CharSequence n = d.getProductName();
        return typeName(d.getType()) + ((n == null || n.length() == 0) ? "" : ": " + n);
    }

    static String describe(AudioDeviceInfo d) {
        return d == null ? "nessuno (uscita predefinita)" : "id " + d.getId() + " · " + label(d);
    }

    static int match(AudioDeviceInfo requested, AudioDeviceInfo routed) {
        if (requested == null) return 0;
        if (routed == null) return -1;
        return routed.getId() == requested.getId() ? 1 : -1;
    }

    private Devices() {}
}
