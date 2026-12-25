package com.alessandro.subcuffie;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("sub_cuffie", Context.MODE_PRIVATE);
    }

    static SharedPreferences raw(Context c) { return sp(c); }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    static void load(Context c) {
        SharedPreferences s = sp(c);
        Live.delayMs = clamp(s.getInt("delay", 0), -2000, 2000);
        Live.source = clamp(s.getInt("src", 1), 0, 1);
        Live.subOut = clamp(s.getInt("subOut", 0), 0, 3);   // 1.19: 3 = Wi-Fi (Mate 10)
        Live.wifiIp = s.getString("wifiIp", "");
        Live.subUsage = clamp(s.getInt("subUsage", 0), 0, 1);
        Live.appSendsCar = s.getBoolean("appCar", true);
        Live.subVolPct = clamp(s.getInt("subVol", 100), 0, 800);
        Live.carVolPct = clamp(s.getInt("carVol", 100), 0, 400);
        Live.masterVolPct = clamp(s.getInt("masterVol", 100), 0, 100);   // 1.23
        Live.lpOn = false; // filtro sub rimosso, anche se era salvato acceso
        Live.lpHz = clamp(s.getInt("lpHz", 120), 40, 250);
        Live.invert = s.getBoolean("inv", false);
        Live.followVol = s.getBoolean("follow", false);
        Live.calibratedDiffMs = s.getInt("calDiff", Integer.MIN_VALUE);   // 1.27
        Live.forceAa = s.getBoolean("forceAa", false);   // 1.36
        AutoVol.load(c);   // 1.43
        MicSync.load(c);   // 1.44
    }

    static void save(Context c) {
        sp(c).edit()
                .putInt("delay", Live.delayMs)
                .putInt("src", Live.source)
                .putInt("subOut", Live.subOut)
                .putString("wifiIp", Live.wifiIp == null ? "" : Live.wifiIp)
                .putInt("subUsage", Live.subUsage)
                .putBoolean("appCar", Live.appSendsCar)
                .putInt("subVol", Live.subVolPct)
                .putInt("carVol", Live.carVolPct)
                .putInt("masterVol", Live.masterVolPct)
                .putBoolean("lpOn", false)
                .putInt("lpHz", Live.lpHz)
                .putBoolean("inv", Live.invert)
                .putBoolean("follow", Live.followVol)
                .putInt("calDiff", Live.calibratedDiffMs)
                .putBoolean("forceAa", Live.forceAa)
                .apply();
    }

    /** 1.36: modalità Android Auto forzata a mano. */
    static boolean forceAaSubMode(Context c) { return sp(c).getBoolean("forceAa", false); }

    private Prefs() {}
}
