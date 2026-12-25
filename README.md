# Sub Cuffie

**Versione 1.62** · pacchetto `com.alessandro.subcuffie` (`versionCode` 63)

Sub Cuffie è un'app Android che pilota un **subwoofer attivo** (per esempio un JBL BassPro Lite) collegato all'uscita cuffie del telefono, cioè la porta **USB-C tramite DAC/adattatore con uscita RCA** oppure il jack da 3,5 mm, **in parallelo all'impianto dell'auto**. La musica arriva all'auto tramite **Android Auto Wireless** (Toyota C-HR 1.8 Hybrid) oppure tramite **Bluetooth**, mentre l'app cattura l'audio in riproduzione e ne manda una copia, ritardata in modo regolabile, all'uscita del subwoofer. Il ritardo serve ad allineare il subwoofer con le casse dell'auto.

In alternativa all'uscita cablata, la copia per il sub può essere inviata via Wi-Fi a un Huawei Mate 10 Pro che esegue l'app «Sub Ricevitore».


## Galleria dal vivo (Toyota C-HR + JBL BassPro Lite)

| Schermata Controllo (v1.62) | Plancia Toyota C-HR (Android Auto + USB-C) | JBL BassPro Lite sottosedile |
| :---: | :---: | :---: |
| <img src="docs/sub-cuffie-controllo.jpg" alt="Sub Cuffie v1.62 schermata Controllo" width="240" /> | <img src="docs/toyota-chr-setup.jpg" alt="Setup Toyota C-HR con Android Auto wireless e Sub Cuffie" width="240" /> | <img src="docs/jbl-basspro-lite-sottosedile.jpg" alt="Subwoofer attivo JBL BassPro Lite montato sottosedile" width="320" /> |

- **Breve video dimostrativo in auto:** [demo-in-auto.mp4](https://github.com/mediterraneo9000/sub-cuffie/raw/main/docs/demo-in-auto.mp4)

## Funzionalità principali (v1.62)

- **Audio a doppio flusso a banda piena.** L'app cattura il mix multimediale (sorgente «Sistema (motore)» tramite il motore di sistema avviato con il Debug wireless, oppure sorgente «Normale» tramite MediaProjection) e ne riproduce una copia sull'uscita del subwoofer, con una riserva di ritardo di 1000 ms. Il filtro passa-basso software del sub è stato rimosso: la copia in cuffia resta il segnale catturato, modificato solo nel volume (`Live.lpOn` è sempre forzato a `false` in `Prefs`). Il taglio delle frequenze resta quindi affidato al filtro del subwoofer stesso. In Bluetooth ad alta qualità (stato 7) l'app può inviare anche una propria copia alle casse dell'auto; in Android Auto (stato 8) musica e navigatore vanno direttamente all'auto e l'app manda solo la copia al sub su USB-C, con uso `USAGE_ALARM` e bassa latenza.
- **Ritardo regolabile.** Cursore del ritardo da −2000 a +2000 ms (a passi di 5 ms), pulsanti −50 / −5 / 0 / +5 / +50 e pulsanti di rifinitura **−1 ms / +1 ms**. Verso il + si ritarda il sub, verso il − si riduce la riserva. `DelayLine` applica un crossfade di circa 1,3 ms quando il ritardo cambia, per evitare click.
- **Sincronizzazione automatica con il microfono interno (`MicSync`).** Attiva solo in Android Auto (stato 8). Confronta, tramite cross-correlazione normalizzata con risoluzione di 1 ms, l'inviluppo sopra i 500 Hz dell'audio catturato con quello ripreso dal microfono, condiviso con `AutoVol`, che usa solo il microfono interno del telefono (`TYPE_BUILTIN_MIC`).
  - **Blocco iniziale:** il riferimento si aggancia quando almeno **5 delle ultime 6** misure concordano entro ±5 ms (dalla 1.60). Dopo il blocco l'app applica da sola il ritardo iniziale (`AUTO_APPLY`), calcolato come riferimento meno latenza d'uscita del sub.
  - **Inseguimento continuo della deriva:** dopo il blocco, la deriva viene filtrata con una mediana su 5 letture e corretta di ±1 ms ogni 3 s, con zona morta di ±2 ms e limite di ±40 ms.
  - **Riallineamento automatico (1.62):** se almeno 5 delle ultime 6 misure concordi si discostano di **più di ±20 ms** dal riferimento, e il nuovo riferimento dista anch'esso più di 20 ms, l'app adotta il nuovo riferimento e riapplica il ritardo (`AUTO_REAPPLY`), solo in Android Auto e non in Wi-Fi.
- **Volume dinamico (`AutoVol`).** «Volume sub da microfono»: confronta il livello sopra i 500 Hz ripreso dal microfono interno con il livello dell'audio catturato e modula dolcemente il volume del sub, con moltiplicatore limitato a 1,25. Il riferimento del 100% può essere fissato a mano o appreso automaticamente.
  - **Recupero automatico del microfono silenziato (1.61):** se il microfono restituisce PCM esattamente a zero per almeno 1 s, il moltiplicatore resta fermo all'ultimo valore valido; dopo 5 s di zeri l'app chiude e riapre il microfono interno (stesso percorso e stessa frequenza di campionamento), con almeno 8 s tra un tentativo e l'altro.
- **Autocalibrazione acustica (`AutoCalib`).** «AUTOCALIBRA» riproduce brevi chirp verso l'auto e verso il sub, li registra con il microfono interno e calcola il ritardo necessario.
- **Interfaccia a quattro schede:** **Volumi**, **Controllo**, **Uscite** e **Debug**, con barra in basso.
  - *Volumi:* volume unico (MasterVol, −10% / Muto / +10%), bilanciamento «Auto (BT)» e «Sub», volume dinamico da microfono.
  - *Controllo:* AVVIA/FERMA, RIALLINEA, ritardo con i pulsanti ±1 ms, AUTOCALIBRA, auto-sync della deriva, stato live del microfono.
  - *Uscite:* scelta dell'uscita del sub (Auto, Jack 3,5 mm, USB-C, Wi-Fi Mate 10), inversione di fase, modalità Android Auto forzata.
  - *Debug:* sorgente, motore di sistema (associazione e avvio), log CSV condivisibile, test del microfono.
- **Schermata Android Auto (`SubCarAppService`, `VolumeCarScreen`).** Volume unico con MUTE e AVVIA/FERMA sullo schermo dell'auto. Nota: nel manifest attuale `SubCarAppService` non è dichiarato, e non compare nemmeno nel manifest dell'APK 1.62.
- **Motore di sistema tramite Debug wireless** (`Elevation`, `AdbManager`, `EngineClient`, `engine/`): associazione una sola volta, poi avvio del motore con uid shell per la cattura privilegiata dell'audio.

## Struttura del progetto

```
.
├── build.gradle            # plugin Android Gradle 8.5.2
├── settings.gradle         # repository (Google, Maven Central, JitPack), modulo :app
├── gradle.properties
└── app/
    ├── build.gradle        # applicationId, SDK, dipendenze
    ├── AndroidManifest.xml
    ├── res/                # icone, colori, nome app, percorsi FileProvider
    └── src/com/alessandro/subcuffie/
        ├── MainActivity.java        # interfaccia a 4 schede
        ├── SubService.java          # servizio in primo piano: cattura, copie, ritardi, stati
        ├── Audio.java               # AudioTrack stereo e guadagno
        ├── DelayLine.java           # linea di ritardo con crossfade
        ├── Dsp.java                 # upsampler, passa-basso LR4, passa-alto per la copia auto
        ├── Routes.java, Devices.java# riconoscimento di uscite e dispositivi
        ├── MicSync.java             # sincronizzazione automatica e riallineamento
        ├── AutoVol.java             # volume dinamico e microfono interno
        ├── AutoCalib.java           # autocalibrazione acustica
        ├── UsbMicTest.java          # test del livello del microfono
        ├── MasterVol.java           # volume unico condiviso
        ├── SubCarAppService.java, VolumeCarScreen.java  # schermata Android Auto
        ├── WifiLink.java            # uscita Wi-Fi verso «Sub Ricevitore»
        ├── Elevation.java, AdbManager.java, SelfCert.java, PairReceiver.java, EngineClient.java
        ├── DebugLogger.java         # log CSV di telemetria
        ├── Live.java, Prefs.java, Notif.java, BuildStamp.java
        └── engine/                  # Engine.java, FakeContext.java, Workarounds.java
```

Le sorgenti Java si trovano direttamente in `app/src/` (non in `app/src/main/java`): i percorsi sono impostati in `app/build.gradle`.

Dipendenze: `com.github.MuntashirAkon:libadb-android:3.1.1`, `org.conscrypt:conscrypt-android:2.5.3`, `androidx.car.app:app:1.4.0`. `engine/FakeContext.java` e `engine/Workarounds.java` sono adattati da [scrcpy](https://github.com/Genymobile/scrcpy) (Apache License 2.0).

## Requisiti

- Android **10 (API 29)** o successivo; `compileSdk` e `targetSdk` **34**.
- Android SDK Platform 34 e Build Tools 34.0.0.
- **JDK 17** per eseguire Android Gradle Plugin 8.5.2 (il bytecode prodotto è compatibile con Java 11: `sourceCompatibility`/`targetCompatibility` sono `VERSION_11`).
- **Gradle 8.7** o compatibile con AGP 8.5.2. Il progetto non include il Gradle Wrapper.
- Per la cattura di sistema: Debug wireless attivo e motore associato dal telefono.

## Compilazione

1. Crea `local.properties` nella radice del progetto con il percorso dell'SDK (il file non è incluso ed è escluso da Git):

   ```properties
   sdk.dir=/percorso/del/Android/sdk
   ```

   In alternativa imposta la variabile d'ambiente `ANDROID_HOME`.

2. Compila:

   ```bash
   gradle :app:assembleRelease
   # oppure, per la variante debug firmata con la chiave di debug:
   gradle :app:assembleDebug
   ```

   L'APK release viene generato in `app/build/outputs/apk/release/` **non firmato**, perché il progetto non contiene configurazioni di firma.

3. Per firmare l'APK release, allinea e firma con una tua chiave, senza inserire password nel repository:

   ```bash
   zipalign -f -p 4 app/build/outputs/apk/release/app-release-unsigned.apk SubCuffie-aligned.apk
   apksigner sign --ks "$KEYSTORE_FILE" --ks-pass env:KEYSTORE_PASSWORD --out SubCuffie.apk SubCuffie-aligned.apk
   apksigner verify --verbose SubCuffie.apk
   ```

   `KEYSTORE_FILE` e `KEYSTORE_PASSWORD` sono variabili d'ambiente da impostare localmente.

## Permessi principali

Microfono (`RECORD_AUDIO`), servizi in primo piano di tipo media projection e media playback, notifiche, wake lock, rete e Wi-Fi (Debug wireless locale e uscita Wi-Fi), `WRITE_SECURE_SETTINGS`.
