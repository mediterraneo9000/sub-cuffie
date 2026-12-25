package com.alessandro.subcuffie;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.car.app.CarAppService;
import androidx.car.app.Session;
import androidx.car.app.validation.HostValidator;

/**
 * 1.24: servizio Android Auto (categoria IOT, androidx.car.app 1.4.0). Mostra sullo schermo della Toyota C-HR
 * il volume unico con il tasto MUTE rosso. Non è un'app multimediale: non prende il fuoco audio di Spotify.
 */
public class SubCarAppService extends CarAppService {
    @NonNull @Override public HostValidator createHostValidator() {
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;   // APK installato a mano (sideload)
    }

    @NonNull @Override public Session onCreateSession() {
        Session s = new Session() {
            @NonNull @Override public androidx.car.app.Screen onCreateScreen(@NonNull Intent intent) {
                if (!Live.running) Prefs.load(getCarContext());   // valori salvati se l'app non è ancora partita
                return new VolumeCarScreen(getCarContext());
            }
        };
        // 1.36: segnala che Android Auto è connesso finché la sessione è viva
        s.getLifecycle().addObserver((androidx.lifecycle.LifecycleEventObserver) (owner, ev) -> {
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_CREATE) Live.aaConnected = true;
            else if (ev == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) Live.aaConnected = false;
        });
        return s;
    }
}
