package com.alessandro.subcuffie;

import android.content.Context;

/**
 * 1.24: volume unico condiviso tra la scheda Controllo del telefono e lo schermo Android Auto (C-HR).
 * Stessa logica dei tasti della 1.23: limita 0..100, ricorda il valore prima del muto, salva in Prefs.
 * Tocca solo Live.masterVolPct (che il motore audio legge già a ogni blocco): motore, Wi-Fi, buffer e ritardi invariati.
 */
final class MasterVol {
    static volatile int beforeMute = 100;   // ultimo volume unico > 0 (per «Riattiva»)

    static synchronized int get() { return Live.masterVolPct; }

    static synchronized boolean isMuted() { return Live.masterVolPct == 0; }

    static synchronized void set(Context c, int v) {
        Live.masterVolPct = Math.max(0, Math.min(100, v));
        if (Live.masterVolPct > 0) beforeMute = Live.masterVolPct;
        Prefs.save(c);
    }

    static synchronized void add(Context c, int d) { set(c, Live.masterVolPct + d); }

    /** Muto <-> ripristina il volume precedente (100% se non ce n'è uno). */
    static synchronized void toggleMute(Context c) {
        if (Live.masterVolPct > 0) {
            beforeMute = Live.masterVolPct;
            set(c, 0);
        } else {
            set(c, beforeMute > 0 ? beforeMute : 100);
        }
    }

    private MasterVol() {}
}
