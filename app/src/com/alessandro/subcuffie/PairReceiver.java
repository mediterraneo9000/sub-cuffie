package com.alessandro.subcuffie;

import android.app.NotificationManager;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** Receives the pairing code typed in the notification's inline reply field. */
public class PairReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        Bundle r = RemoteInput.getResultsFromIntent(intent);
        CharSequence cs = r == null ? null : r.getCharSequence(Notif.KEY_CODE);
        if (cs == null) return;
        String code = null;
        int port = -1;
        for (String tok : cs.toString().trim().split("[^0-9]+")) {
            if (tok.isEmpty()) continue;
            if (tok.length() == 6 && code == null) code = tok;
            else if (tok.length() >= 4 && tok.length() <= 5) port = Integer.parseInt(tok);
        }
        final Context app = context.getApplicationContext();
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (code == null) {
            nm.notify(Notif.ID_PAIR, Notif.pairing(app, "✘ Il codice deve avere 6 cifre. Riprova.", true));
            return;
        }
        nm.notify(Notif.ID_PAIR, Notif.pairing(app, "Associazione in corso…", false));
        final PendingResult pr = goAsync();
        final String fCode = code;
        final int fPort = port;
        Live.pairBusy = true; Live.engineErr = false; Live.engineStep = "Associazione in corso…";
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> android.widget.Toast.makeText(app, "Associazione in corso...", android.widget.Toast.LENGTH_SHORT).show());
        new Thread(() -> {
            String res = Elevation.pair(app, fCode, fPort);
            Live.engineLog = res;
            boolean okp = res.startsWith("✔");
            Live.pairBusy = false; Live.engineErr = !okp;
            Live.engineStep = okp ? "Associato ✔ — ora premi «Avvia motore»" : "Errore associazione: " + res.replace("✘ ", "");
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> android.widget.Toast.makeText(app, okp ? "✔ Associazione riuscita" : "✘ Associazione fallita", android.widget.Toast.LENGTH_LONG).show());
            nm.notify(Notif.ID_PAIR, Notif.pairing(app, res, !res.startsWith("✔")));
            pr.finish();
        }).start();
    }
}
