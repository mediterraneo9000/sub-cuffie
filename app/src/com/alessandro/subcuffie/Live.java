package com.alessandro.subcuffie;

/** Shared settings + diagnostics between activity and service (same process). */
final class Live {
    // settings
    static volatile int delayMs = 0;             // -2000..+2000 relativo: il sub ha 1000 ms di riserva; >0 ritarda il sub, <0 riduce la riserva (sotto -1000 ritarda la copia auto se la manda l'app)
    static volatile int source = 1;              // 0 normale (MediaProjection), 1 sistema (motore via Debug wireless)
    static volatile int subOut = 0;              // 0 auto, 1 jack 3,5 mm, 2 USB-C, 3 Wi-Fi (Mate 10) [1.19]
    static volatile String wifiIp = "";          // 1.19: IP manuale del Mate 10 (vuoto = automatico)
    static volatile boolean wifiActive = false;  // 1.19: la copia sub esce in Wi-Fi
    static volatile int subUsage = 0;            // 0 musica, 1 sveglia (volume separato)
    static volatile boolean appSendsCar = true;  // se Spotify finisce sulle cuffie, l'app manda lei la copia all'auto
    static volatile int subVolPct = 100;         // 0..800
    static volatile int carVolPct = 100;         // 0..400 (copia Bluetooth mandata dall'app)
    static volatile int masterVolPct = 100;      // 1.23: volume unico 0..100, moltiplica copia sub e copia auto
    static volatile boolean lpOn = false;
    static volatile int lpHz = 120;              // 40..250
    static volatile boolean invert = false;
    static volatile boolean followVol = false;   // il sub segue il volume musica del telefono/auto

    // engine
    static volatile String engineStatus = "sconosciuto";
    static volatile String engineLog = "";
    static volatile boolean engineBusy = false;
    static volatile boolean pairBusy = false;     // 1.35: associazione in corso
    static volatile boolean engineErr = false;    // 1.35: ultima operazione motore fallita (LED rosso)
    static volatile String engineStep = "";       // 1.35: riga di stato live accanto al LED

    // diagnostics
    static volatile boolean running = false;
    static volatile boolean sysRunning = false;
    static volatile String lastError = "";
    static volatile float level = 0f;
    static volatile long lastSoundMs = 0;
    static volatile long startedMs = 0;
    static volatile int rate = 0;
    static volatile int state = 0;               // 0 sconosciuto, 1 originale su BT -> solo copia sub, 2 originale sulle cuffie -> l'app manda anche l'auto, 3 nessuna cuffia
    static volatile String origDev = "-";
    static volatile String origHow = "";
    static volatile String btDev = "-";
    static volatile String outputs = "-";
    static volatile String subReq = "-", subRouted = "-";
    static volatile int subMatch = 0;            // 1 ok, -1 diverso, 0 n/d
    static volatile boolean subMuted = false;
    static volatile String carReq = "-", carRouted = "-";
    static volatile int carMatch = 0;
    static volatile boolean carActive = false, carMuted = false;
    static volatile int subDelayApplied = 0, carDelayApplied = 0;
    static volatile int subOutMs = -1, carOutMs = -1;
    static volatile String carSync = "";       // 1.25: car output latency lock status
    static volatile int drops = 0, underruns = 0;
    static volatile boolean hq = false;          // 1.13: cattura 48 kHz stereo, originale deviato (cassa ritardata dall'app)
    static volatile String hqMsg = "";          // 1.13: perché la cassa non si può ritardare adesso
    static volatile int origFlips = 0;           // 1.11: quante volte l'originale è passato tra cuffie e Bluetooth
    static volatile int subLostMs = 0;           // 1.11: audio della copia sub perso quando Android ha ricreato l'uscita
    static volatile String note = "";
    static volatile boolean origLowered = false;
    static volatile String routeMsg = "";
    static volatile int musicVol = -1, musicVolMax = -1;
    static volatile int alarmVol = -1, alarmVolMax = -1;
    static volatile String carState = "-";      // perché la copia auto è attiva / non attiva
    static volatile String carStream = "-";     // flusso usato dalla copia auto
    static volatile float carLevel = 0f;        // picco della copia auto scritta (dopo volume)
    static volatile String mrBt = "-";          // percorso Bluetooth visto da MediaRouter
    static volatile String carGets = "-";       // 1.8: cosa arriva davvero all'auto adesso
    static volatile String engineRoute = "";    // 1.8: ultima risposta del motore sul percorso
    static volatile String carName = "";        // 1.8: nome dell'ultima uscita Bluetooth vista (es. BT_RADIO)

    // 1.27: acoustic auto-calibration + persistent buffer diff reference
    static volatile int calibratedDiffMs = Integer.MIN_VALUE;   // saved (carOutMs - subOutMs) across restarts
    static volatile long delayChangedMs = 0;                    // timestamp of last manual delay edit
    static volatile boolean delayDirty = false;                 // save calibratedDiffMs after 3 s settle
    static volatile boolean calibRunning = false;
    static volatile int calibOk = 0;                            // 0 idle/running, 1 ok, -1 error
    static volatile String calibStatus = "";
    static volatile String calibLog = "";                            // 1.28: mic routing / level / SNR diagnostics

    // 1.34: raw telemetry for the CSV debug log (written on the 500 ms tick, read by DebugLogger)
    static volatile int compMs = 0, carUnderruns = 0;
    static volatile long carTsFrames = -1, carTsNs = -1, subTsFrames = -1, subTsNs = -1;
    static volatile long carWrittenFrames = 0, subWrittenFrames = 0;
    static volatile int subSteadyMs = -1;          // last sub buffer seen with subTr settled (>2 s old, >=40 ms)
    static volatile String calibGuardNote = "";    // 1.34: AUTOCALIBRA guard on subOutMs < 40 ms

    // 1.36: Android Auto + sub USB-C
    static volatile boolean aaConnected = false;  // sessione SubCarAppService viva (schermo Android Auto)
    static volatile boolean forceAa = false;      // interruttore manuale in Uscite
    static volatile boolean aaMode = false;       // stato 8 attivo
    static volatile String aaWhy = "";            // come è stato rilevato Android Auto
    static volatile int inRms = 0;                // RMS 0..32767 dell'audio catturato (ultimi ~500 ms)

    // 1.50: metriche live MicSync esposte alla UI (scritte solo da MicSync, lette da MainActivity)
    static volatile int micLagMs = -1;            // ultimo lag confidente (ms), -1 se non agganciato
    static volatile float micCorr = 0f;           // correlazione Pearson (0..1)
    static volatile boolean micSyncLocked = false;// true quando MicSync ha un lag confidente
    static volatile long micLagAtMs = 0L;         // SystemClock.elapsedRealtime() dell'ultimo lag confidente

    private Live() {}
}
