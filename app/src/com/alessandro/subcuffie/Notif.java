package com.alessandro.subcuffie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

final class Notif {
    static final String CH = "sub_cuffie";
    static final String CH_PAIR = "sub_cuffie_pair";
    static final int ID_RUN = 1;
    static final int ID_PAIR = 3;
    static final String KEY_CODE = "codice";

    static void channel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CH, "Sub Cuffie", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Copia per il subwoofer attiva");
        nm.createNotificationChannel(ch);
        NotificationChannel p = new NotificationChannel(CH_PAIR, "Associazione Debug wireless", NotificationManager.IMPORTANCE_HIGH);
        p.setDescription("Campo per scrivere il codice di associazione");
        nm.createNotificationChannel(p);
    }

    static PendingIntent open(Context c) {
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static Notification running(Context c) {
        PendingIntent stop = PendingIntent.getService(c, 10, new Intent(c, SubService.class).setAction(SubService.ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(c, CH)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Sub Cuffie attivo")
                .setContentText("Copia della musica sulle cuffie / subwoofer")
                .setOngoing(true)
                .setContentIntent(open(c))
                .addAction(new Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_stop), "Ferma", stop).build())
                .build();
    }

    static Notification pairing(Context c, String text, boolean withInput) {
        channel(c);
        Notification.Builder b = new Notification.Builder(c, CH_PAIR)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Sub Cuffie · associazione")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open(c))
                .setAutoCancel(!withInput);
        if (withInput) {
            RemoteInput ri = new RemoteInput.Builder(KEY_CODE).setLabel("Codice a 6 cifre (opz. porta)").build();
            PendingIntent pi = PendingIntent.getBroadcast(c, 30, new Intent(c, PairReceiver.class),
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_stat), "Inserisci codice", pi)
                    .addRemoteInput(ri).build());
        }
        return b.build();
    }

    private Notif() {}
}
