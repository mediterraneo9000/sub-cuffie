package com.alessandro.subcuffie;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarColor;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Pane;
import androidx.car.app.model.PaneTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

/**
 * 1.24: schermata Android Auto (PaneTemplate, Car API 1) per il volume unico di Sub Cuffie.
 * Vincoli verificati sul bytecode di androidx.car.app 1.4.0:
 *  - azioni del Pane (BODY_WITH_PRIMARY_ACTION): max 2 azioni, 2 con testo, colore di sfondo ammesso -> MUTE rosso + AVVIA/FERMA
 *  - ActionStrip (SIMPLE): max 2 azioni ma max 1 con testo -> −10% / +10% come icone (− e +)
 *  - righe del Pane: max 4 righe, 2 righe di testo ciascuna, nessun click
 */
final class VolumeCarScreen extends Screen {
    private final Handler h = new Handler(Looper.getMainLooper());
    private String lastSnap = "";
    private boolean visible = false;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            String s = snapshot();
            if (!s.equals(lastSnap)) {
                lastSnap = s;
                invalidate();
            }
            h.postDelayed(this, 400);
        }
    };

    VolumeCarScreen(CarContext ctx) {
        super(ctx);
        getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override public void onStart(@NonNull LifecycleOwner owner) {
                visible = true;
                lastSnap = snapshot();
                h.removeCallbacks(refresh);
                h.postDelayed(refresh, 400);
            }
            @Override public void onStop(@NonNull LifecycleOwner owner) {
                visible = false;
                h.removeCallbacks(refresh);
            }
        });
    }

    private static String outName() {
        if (Live.subOut == 3 || Live.wifiActive) return "Wi-Fi";
        if (Live.subOut == 1) return "Jack";
        if (Live.subOut == 2) return "USB-C";
        return "Auto";
    }

    private static String snapshot() {
        return Live.masterVolPct + "|" + Live.running + "|" + Live.delayMs + "|" + Live.subOut + "|" + Live.wifiActive
                + "|" + Live.subDelayApplied + "|" + Live.carDelayApplied + "|" + Live.carActive + "|" + MasterVol.beforeMute;
    }

    private void changed() {
        lastSnap = snapshot();
        invalidate();
    }

    private CarIcon icon(int res) {
        return new CarIcon.Builder(IconCompat.createWithResource(getCarContext(), res)).build();
    }

    @NonNull @Override public Template onGetTemplate() {
        Context c = getCarContext();
        int vol = Live.masterVolPct;
        boolean muted = vol == 0;

        String d = (Live.delayMs > 0 ? "+" : Live.delayMs < 0 ? "−" : "") + Math.abs(Live.delayMs) + " ms";
        Row r1 = new Row.Builder()
                .setTitle("Volume unico: " + (muted ? "MUTO (0%)" : vol + "%"))
                .addText("Ritardo: " + d + " · " + (Live.running ? "sub " + Live.subDelayApplied + " ms, auto " + Live.carDelayApplied + " ms" : "inattivo"))
                .build();
        Row r2 = new Row.Builder()
                .setTitle("Stato: " + (Live.running ? "ATTIVO (" + outName() + ")" : "FERMO"))
                .addText(muted ? "Premi RIATTIVA per tornare a " + (MasterVol.beforeMute > 0 ? MasterVol.beforeMute : 100) + "%"
                        : "MUTE rosso: silenzia subito sub e copie")
                .build();

        Action mute = new Action.Builder()
                .setTitle(muted ? "RIATTIVA" : "MUTE")
                .setBackgroundColor(muted ? CarColor.GREEN : CarColor.RED)
                .setOnClickListener(() -> { MasterVol.toggleMute(c); changed(); })
                .build();
        Action run = new Action.Builder()
                .setTitle(Live.running ? "FERMA" : "AVVIA")
                .setOnClickListener(() -> { toggleRun(); changed(); })
                .build();

        Pane pane = new Pane.Builder()
                .addRow(r1)
                .addRow(r2)
                .addAction(mute)
                .addAction(run)
                .build();

        ActionStrip strip = new ActionStrip.Builder()
                .addAction(new Action.Builder().setIcon(icon(R.drawable.ic_car_minus))
                        .setOnClickListener(() -> { MasterVol.add(c, -10); changed(); }).build())
                .addAction(new Action.Builder().setIcon(icon(R.drawable.ic_car_plus))
                        .setOnClickListener(() -> { MasterVol.add(c, +10); changed(); }).build())
                .build();

        return new PaneTemplate.Builder(pane)
                .setTitle("Sub Cuffie")
                .setHeaderAction(Action.APP_ICON)
                .setActionStrip(strip)
                .build();
    }

    private void toggleRun() {
        Context c = getCarContext();
        try {
            if (Live.running) {
                // stesso comando del tasto «Ferma» della notifica (PendingIntent: ammesso anche da servizio)
                PendingIntent.getService(c, 10, new Intent(c, SubService.class).setAction(SubService.ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT).send();
                return;
            }
            if (Live.source != 1) {
                toast("Per avviare serve il permesso di cattura: premi AVVIA sul telefono");
                return;
            }
            c.startForegroundService(new Intent(c, SubService.class).putExtra("system", true));
        } catch (Exception e) {
            toast("Android non permette di avviare da qui: usa AVVIA sul telefono");
        }
    }

    private void toast(String s) {
        try { CarToast.makeText(getCarContext(), s, CarToast.LENGTH_LONG).show(); } catch (Exception ignored) {}
    }
}
