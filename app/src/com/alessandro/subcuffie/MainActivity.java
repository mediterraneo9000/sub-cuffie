package com.alessandro.subcuffie;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 1.23: grafica a 4 schede (Controllo, Volumi, Uscite, Debug) con barra in basso, senza scorrimento sulle schede
 * dei controlli. Solo interfaccia: avvio/arresto, ritardo, volumi, uscite, Wi-Fi e motore chiamano la stessa logica della 1.22.
 */
public class MainActivity extends Activity {
    private static final int REQ_PROJ = 1;
    private static final int REQ_CALIB_MIC = 4;

    // palette 1.23
    private static final int BG = 0xFF0E1116, CARD = 0xFF181D26, BORDER = 0xFF262E3D, CARD2 = 0xFF202734;
    private static final int ACCENT = 0xFF2DD4BF, ON_ACCENT = 0xFF06221E, WHITE = 0xFFFFFFFF, MUTED = 0xFF8B95A7;
    private static final int LED_G = 0xFF22C55E, LED_A = 0xFFF59E0B, LED_R = 0xFFEF4444, LED_X = 0xFF6B7280;
    private TextView engLed, engLine;
    private long assocAt = 0;
    private Button bAssocia, bAvviaEng, bFermaEng;
    private int audioPending = 0; private long audioPendingAt = 0; // 1.35: 1 avvio, 2 arresto
    private static final int OK = 0xFF34D399, OFF = 0xFF6B7280, DANGER = 0xFFF87171, AMBER = 0xFFF5A623;

    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView status, delayLbl, subVolLbl, carVolLbl, masterLbl, engStatus, engLog, routeLbl, wifiLbl, logLbl;
    private TextView stateTxt, stateDot, tabTitle;
    private SeekBar delaySeek, subVolSeek, carVolSeek, masterSeek;
    private Button startBtn, realignBtn, muteBtn, calibBtn;
    private volatile boolean realignRestartSent = false;
    private TextView calibLbl;
    private boolean pendingCalib = false;
    // 1.50: lettura live dello scarto sync misurato dal microfono (Volumi + Controllo)
    private TextView syncBadgeLbl, syncVolMainLbl, syncVolSubLbl, syncVolRecLbl, syncCtrlLbl;
    private Button syncApplyBtn, syncCtrlApplyBtn;
    private int lastRecDelayMs = Integer.MIN_VALUE;
    private EditText edCode, edPort, edIp;
    private LinearLayout enginePanel, wifiPanel;
    private View root;
    private final View[] tabs = new View[4];
    private final LinearLayout[] tabBtns = new LinearLayout[4];
    private final TextView[] tabLbls = new TextView[4];
    private final View[] tabInds = new View[4];
    private final Button[] outPills = new Button[4];
    private final Button[] srcPills = new Button[2];
    private int curTab = 0;
    // 1.24: il valore prima del muto sta in MasterVol.beforeMute (condiviso con lo schermo Android Auto)
    private boolean resumed;
    private long lastPing = 0;
    private boolean pinging = false;

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.load(this);
        Notif.channel(this);
        DebugLogger.init(this);   // 1.34
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 3);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        setContentView(build());
        if (b != null) showTab(b.getInt("tab", 0));
        h.post(tick);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", curTab);
    }

    private void updateWifiPanel() {
        // 1.23: la scheda Wi-Fi resta sempre visibile nella scheda Uscite (stato + IP manuale)
        WifiLink.uiWant(resumed && Live.subOut == 3);
        // 1.42: pannello Wi-Fi solo con uscita Wi-Fi (Mate 10)
        if (wifiPanel != null) wifiPanel.setVisibility(Live.subOut == 3 ? View.VISIBLE : View.GONE);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateWifiPanel();
    }

    @Override protected void onPause() {
        resumed = false;
        WifiLink.uiWant(false);   // while capturing in Wi-Fi mode the service keeps the listener
        super.onPause();
    }

    @Override protected void onDestroy() {
        h.removeCallbacks(tick);
        UsbMicTest.stop();   // 1.41
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (curTab != 0) { showTab(0); return; }
        super.onBackPressed();
    }

    // ---------- UI helpers ----------
    private GradientDrawable shape(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        g.setCornerRadius(dp((int) radiusDp));
        return g;
    }

    private TextView tv(String s, float sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    /** 1.35: "lucetta" = solid 14 dp circle with subtle border. */
    private TextView led(int color) {
        TextView t = new TextView(this);
        setLed(t, color);
        return t;
    }
    private void setLed(TextView t, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        g.setStroke(Math.max(1, dp(1)), 0x66FFFFFF);
        t.setBackground(g);
        t.setText("");
    }
    private void busy(Button b, String txt) { if (b == null) return; b.setTag(b.getText()); b.setText(txt); b.setEnabled(false); b.setAlpha(0.6f); b.setBackground(shape(0xFF3A2E12, LED_A, 12)); }
    private void unbusy(Button b) { if (b == null || b.getTag() == null) return; b.setText((CharSequence) b.getTag()); b.setTag(null); b.setEnabled(true); b.setAlpha(1f); b.setBackground(shape(CARD2, BORDER, 12)); }
    private void shortToast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private TextView label(String s) {
        TextView t = tv(s.toUpperCase(), 12, true, MUTED);
        t.setLetterSpacing(0.08f);
        return t;
    }

    private Button btn(String s, View.OnClickListener l) {
        Button x = new Button(this);
        x.setText(s);
        x.setAllCaps(false);
        x.setTextSize(15);
        x.setTypeface(Typeface.DEFAULT_BOLD);
        x.setTextColor(WHITE);
        x.setBackground(shape(CARD2, BORDER, 12));
        x.setMinHeight(0);
        x.setMinimumHeight(0);
        x.setMinWidth(0);
        x.setMinimumWidth(0);
        x.setPadding(dp(4), 0, dp(4), 0);
        x.setStateListAnimator(null);
        x.setOnClickListener(l);
        return x;
    }

    private void stylePill(Button b, boolean sel) {
        b.setBackground(sel ? shape(ACCENT, 0, 12) : shape(CARD2, BORDER, 12));
        b.setTextColor(sel ? ON_ACCENT : WHITE);
    }

    private LinearLayout.LayoutParams lp(int hDp, float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(weight > 0 ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, dp(hDp), weight);
        return p;
    }

    private LinearLayout row(int hDp, View... vs) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < vs.length; i++) {
            LinearLayout.LayoutParams p = lp(hDp, 1f);
            if (i > 0) p.leftMargin = dp(6);
            r.addView(vs[i], p);
        }
        return r;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(shape(CARD, BORDER, 14));
        c.setPadding(dp(14), dp(10), dp(14), dp(12));
        return c;
    }

    private LinearLayout.LayoutParams cardLp(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topDp);
        return p;
    }

    private LinearLayout headRow(String title, TextView value) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = label(title);
        r.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (value != null) r.addView(value);
        return r;
    }

    private abstract static class OnSeek implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar s) {}
        @Override public void onStopTrackingTouch(SeekBar s) {}
    }

    private SeekBar seek(int max, int val, OnSeek l) {
        SeekBar s = new SeekBar(this);
        s.setMax(max);
        s.setProgress(val);
        s.setOnSeekBarChangeListener(l);
        s.setPadding(dp(10), dp(6), dp(10), dp(6));
        s.setMinimumHeight(dp(36));
        try {
            s.getProgressDrawable().setTint(ACCENT);
            s.getThumb().setTint(ACCENT);
        } catch (Exception ignored) {}
        return s;
    }

    @SuppressWarnings("deprecation")
    private Switch sw(String s, boolean v, android.widget.CompoundButton.OnCheckedChangeListener l) {
        Switch c = new Switch(this);
        c.setText(s);
        c.setTextColor(WHITE);
        c.setTextSize(16);
        c.setChecked(v);
        c.setOnCheckedChangeListener(l);
        c.setMinHeight(dp(46));
        c.setSwitchPadding(dp(12));
        try {
            c.getThumbDrawable().setTintList(new android.content.res.ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}}, new int[]{ACCENT, 0xFFB0B8C4}));
            c.getTrackDrawable().setTintList(new android.content.res.ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}}, new int[]{0xFF1B6F66, 0xFF3A4353}));
        } catch (Exception ignored) {}
        return c;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private void save() { Prefs.save(this); }

    // ---------- layout ----------
    private LinearLayout page() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(12), dp(8), dp(12), dp(8));
        return p;
    }

    private View build() {
        LinearLayout rootL = new LinearLayout(this);
        rootL.setOrientation(LinearLayout.VERTICAL);
        rootL.setBackgroundColor(BG);
        rootL.setFocusableInTouchMode(true);   // niente tastiera automatica sull'IP manuale
        root = rootL;
        rootL.setOnApplyWindowInsetsListener((v, in) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets s = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(s.left, s.top, s.right, s.bottom);
            } else {
                v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            }
            return in;
        });

        // slim title bar
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(16), dp(6), dp(16), dp(2));
        TextView app = tv("Sub Cuffie", 17, true, WHITE);
        top.addView(app, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabTitle = tv(EngineClient.version(this), 13, false, MUTED);
        top.addView(tabTitle);
        rootL.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout content = new FrameLayout(this);
        tabs[0] = buildVolumi();
        tabs[1] = buildControllo();
        tabs[2] = buildUscite();
        tabs[3] = buildDebug();
        for (View t : tabs) content.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootL.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        rootL.addView(buildTabBar(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        showTab(0);
        updateWifiPanel();
        updateDelay();
        updateLabels();
        updatePills();
        return rootL;
    }

    private View buildTabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(CARD);
        String[] names = {"Volumi", "Controllo", "Uscite", "Debug"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout t = new LinearLayout(this);
            t.setOrientation(LinearLayout.VERTICAL);
            t.setGravity(Gravity.CENTER);
            View ind = new View(this);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(28), dp(3));
            t.addView(ind, ip);
            TextView l = tv(names[i], 14, true, MUTED);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tp.topMargin = dp(6);
            t.addView(l, tp);
            t.setOnClickListener(v -> showTab(idx));
            bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            tabBtns[i] = t;
            tabLbls[i] = l;
            tabInds[i] = ind;
        }
        View line = new View(this);
        return bar;
    }

    private void showTab(int i) {
        curTab = i;
        for (int k = 0; k < 4; k++) {
            tabs[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
            tabLbls[k].setTextColor(k == i ? ACCENT : MUTED);
            tabInds[k].setBackground(k == i ? shape(ACCENT, 0, 2) : null);
        }
        if (root != null) root.requestFocus();
        hideKeyboard();
    }

    private void hideKeyboard() {
        try {
            android.view.inputmethod.InputMethodManager im = getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (im != null && root != null) im.hideSoftInputFromWindow(root.getWindowToken(), 0);
            if (edIp != null) edIp.clearFocus();
            if (edCode != null) edCode.clearFocus();
            if (edPort != null) edPort.clearFocus();
            if (root != null) root.requestFocus();
        } catch (Exception ignored) {}
    }

    // ---- scheda 2: Controllo ----
    private View buildControllo() {
        LinearLayout p = page();

        // header: stato + AVVIA/FERMA + RIALLINEA
        LinearLayout hd = card();
        hd.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout hdTop = new LinearLayout(this);
        hdTop.setOrientation(LinearLayout.HORIZONTAL);
        hdTop.setGravity(Gravity.CENTER_VERTICAL);
        stateDot = led(LED_X);
        hdTop.addView(stateDot, new LinearLayout.LayoutParams(dp(14), dp(14)));
        stateTxt = tv("FERMO", 18, true, WHITE);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sp.leftMargin = dp(10);
        hdTop.addView(stateTxt, sp);
        hd.addView(hdTop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        startBtn = btn("AVVIA", v -> { if (audioPending != 0) return; if (Live.running) stop(); else start(); });
        startBtn.setTextSize(16);
        realignBtn = btn("RIALLINEA", v -> realign());
        realignBtn.setTextSize(15);
        LinearLayout hdBtns = row(48, startBtn, realignBtn);
        LinearLayout.LayoutParams hbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hbp.topMargin = dp(8);
        hd.addView(hdBtns, hbp);
        p.addView(hd, cardLp(0));

        // Volume unico
        LinearLayout vc = card();
        masterLbl = tv("", 34, true, ACCENT);
        vc.addView(headRow("Volume unico", masterLbl));
        masterSeek = seek(100, Live.masterVolPct, new OnSeek() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean u) {
                if (!u) return;
                setMasterVol(v);
            }
        });
        vc.addView(masterSeek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        muteBtn = btn("Muto", v -> toggleMute());
        LinearLayout vr = row(46, btn("−10%", v -> setMasterVol(Live.masterVolPct - 10)), muteBtn, btn("+10%", v -> setMasterVol(Live.masterVolPct + 10)));
        LinearLayout.LayoutParams vrp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrp.topMargin = dp(4);
        vc.addView(vr, vrp);
        p.addView(vc, cardLp(8));

        // Ritardo
        LinearLayout dc = card();
        delayLbl = tv("", 34, true, ACCENT);
        dc.addView(headRow("Ritardo sub ↔ auto", delayLbl));
        delaySeek = seek(800, (Live.delayMs + 2000) / 5, new OnSeek() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                if (!user) return;
                Live.delayMs = v * 5 - 2000;
                Live.delayChangedMs = SystemClock.elapsedRealtime();
                Live.delayDirty = true;
                save();
                updateDelay();
            }
        });
        dc.addView(delaySeek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        LinearLayout r1 = row(44, btn("−50", v -> addDelay(-50)), btn("−5", v -> addDelay(-5)), btn("0", v -> addDelay(-Live.delayMs)),
                btn("+5", v -> addDelay(5)), btn("+50", v -> addDelay(50)));
        LinearLayout.LayoutParams r1p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1p.topMargin = dp(4);
        dc.addView(r1, r1p);
        LinearLayout r2 = row(44, btn("−1 ms", v -> addDelay(-1)), btn("+1 ms", v -> addDelay(1)));
        LinearLayout.LayoutParams r2p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2p.topMargin = dp(6);
        dc.addView(r2, r2p);
        // 1.50: scarto live dal microfono accanto al ritardo
        LinearLayout syncCtrlRow = new LinearLayout(this);
        syncCtrlRow.setOrientation(LinearLayout.HORIZONTAL);
        syncCtrlRow.setGravity(Gravity.CENTER_VERTICAL);
        syncCtrlLbl = tv("", 12, false, MUTED);
        syncCtrlLbl.setSingleLine(true);
        syncCtrlLbl.setEllipsize(android.text.TextUtils.TruncateAt.END);
        syncCtrlLbl.setVisibility(View.GONE);
        syncCtrlRow.addView(syncCtrlLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        syncCtrlApplyBtn = btn("Applica", v -> applyRecommendedSyncDelay());
        syncCtrlApplyBtn.setTextSize(12);
        syncCtrlApplyBtn.setPadding(dp(10), 0, dp(10), 0);
        syncCtrlApplyBtn.setBackground(shape(0xFF142B2C, ACCENT, 10));
        syncCtrlApplyBtn.setTextColor(ACCENT);
        syncCtrlApplyBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams scbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        scbp.leftMargin = dp(8);
        syncCtrlRow.addView(syncCtrlApplyBtn, scbp);
        LinearLayout.LayoutParams scrp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scrp.topMargin = dp(6);
        dc.addView(syncCtrlRow, scrp);
        calibBtn = btn("AUTOCALIBRA", v -> onCalibClick());
        calibBtn.setTextSize(14);
        calibBtn.setBackground(shape(0xFF142B2C, ACCENT, 12));
        calibBtn.setTextColor(ACCENT);
        LinearLayout.LayoutParams cbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        cbp.topMargin = dp(6);
        dc.addView(calibBtn, cbp);
        calibLbl = tv("", 12, false, MUTED);
        calibLbl.setSingleLine(true);
        calibLbl.setEllipsize(android.text.TextUtils.TruncateAt.END);
        calibLbl.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(4);
        dc.addView(calibLbl, clp);
        p.addView(dc, cardLp(8));

        // 1.44: Auto-sync deriva (mic USB-C)
        LinearLayout msc = card();
        msc.addView(label("Auto-sync deriva (mic)"));
        micSyncSw = sw("Auto-sync deriva (mic)", MicSync.isEnabled(), (b, on) -> {
            if (micSyncUiGuard) return;
            onToggleMicSync(on);
        });
        msc.addView(micSyncSw);
        micSyncLbl = tv(MicSync.statusLine(), 13, false, MUTED);
        micSyncLbl.setMaxLines(3);
        LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mslp.topMargin = dp(4);
        msc.addView(micSyncLbl, mslp);
        Button bLockSync = btn("Fissa sync attuale", v -> {
            if (MicSync.lockCurrentAsRef()) {
                shortToast("Riferimento sync fissato (deriva 0 ms)");
            } else {
                shortToast("Attendi un aggancio stabile con la musica accesa");
            }
            updateMicSyncUi();
        });
        bLockSync.setTextSize(13);
        Button bResetSync = btn("Azzera correzione", v -> {
            MicSync.resetOffset();
            shortToast("Correzione azzerata (0 ms)");
            updateMicSyncUi();
        });
        bResetSync.setTextSize(13);
        LinearLayout msRow = row(42, bLockSync, bResetSync);
        LinearLayout.LayoutParams msRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msRowLp.topMargin = dp(8);
        msc.addView(msRow, msRowLp);
        p.addView(msc, cardLp(8));

        return scrollWrap(p);
    }

    // ---- scheda 1: Volumi ----
    private View buildVolumi() {
        LinearLayout p = page();

        LinearLayout mc = card();
        micConnLbl = tv("", 13, true, OK);
        mc.addView(headRow("Volume dinamico (mic)", micConnLbl));
        micDiscBtn = btn("BLOCCA VOLUME DINAMICO (MIC)", v -> toggleMicVolBlock());
        micDiscBtn.setTextSize(14);
        LinearLayout.LayoutParams mdp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        mdp.topMargin = dp(8);
        mc.addView(micDiscBtn, mdp);
        TextView mcNote = tv("Auto-sync deriva continua a usare il microfono", 12, false, MUTED);
        LinearLayout.LayoutParams mnp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mnp.topMargin = dp(6);
        mc.addView(mcNote, mnp);
        updateMicDiscUi();
        p.addView(mc, cardLp(0));

        // 1.50: Scarto sync misurato dal microfono + tasto Applica
        LinearLayout syc = card();
        syncBadgeLbl = tv("SPENTO", 12, true, MUTED);
        syc.addView(headRow("Scarto sync (mic)", syncBadgeLbl));
        syncVolMainLbl = tv("Non attivo · avvia motore e Auto-sync mic", 14, true, MUTED);
        LinearLayout.LayoutParams svmp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svmp.topMargin = dp(6);
        syc.addView(syncVolMainLbl, svmp);
        LinearLayout syBot = new LinearLayout(this);
        syBot.setOrientation(LinearLayout.HORIZONTAL);
        syBot.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout syInfo = new LinearLayout(this);
        syInfo.setOrientation(LinearLayout.VERTICAL);
        syncVolSubLbl = tv("", 12, false, MUTED);
        syncVolSubLbl.setVisibility(View.GONE);
        syInfo.addView(syncVolSubLbl);
        syncVolRecLbl = tv("", 13, true, ACCENT);
        syncVolRecLbl.setVisibility(View.GONE);
        LinearLayout.LayoutParams svrp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svrp.topMargin = dp(2);
        syInfo.addView(syncVolRecLbl, svrp);
        syBot.addView(syInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        syncApplyBtn = btn("Applica", v -> applyRecommendedSyncDelay());
        syncApplyBtn.setTextSize(14);
        syncApplyBtn.setPadding(dp(16), 0, dp(16), 0);
        syncApplyBtn.setBackground(shape(0xFF142B2C, ACCENT, 12));
        syncApplyBtn.setTextColor(ACCENT);
        syncApplyBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams sabp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        sabp.leftMargin = dp(10);
        syBot.addView(syncApplyBtn, sabp);
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbp.topMargin = dp(6);
        syc.addView(syBot, sbp);
        p.addView(syc, cardLp(8));

        LinearLayout bc = card();
        bc.addView(label("Bilanciamento"));

        carVolLbl = tv("", 28, true, ACCENT);
        LinearLayout cr = headRow("", carVolLbl);
        ((TextView) cr.getChildAt(0)).setText("Auto (BT)");
        ((TextView) cr.getChildAt(0)).setTextSize(17);
        ((TextView) cr.getChildAt(0)).setTextColor(WHITE);
        ((TextView) cr.getChildAt(0)).setTypeface(Typeface.DEFAULT_BOLD);
        ((TextView) cr.getChildAt(0)).setLetterSpacing(0f);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(8);
        bc.addView(cr, hp);
        carVolSeek = seek(400, Live.carVolPct, new OnSeek() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean u) {
                if (!u) return;
                setCarVol(v);
            }
        });
        bc.addView(carVolSeek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        bc.addView(row(44, btn("−10", v -> setCarVol(Live.carVolPct - 10)), btn("100%", v -> setCarVol(100)),
                btn("+10", v -> setCarVol(Live.carVolPct + 10)), btn("Max 400%", v -> setCarVol(400))));

        subVolLbl = tv("", 28, true, ACCENT);
        LinearLayout sr = headRow("", subVolLbl);
        ((TextView) sr.getChildAt(0)).setText("Sub");
        ((TextView) sr.getChildAt(0)).setTextSize(17);
        ((TextView) sr.getChildAt(0)).setTextColor(WHITE);
        ((TextView) sr.getChildAt(0)).setTypeface(Typeface.DEFAULT_BOLD);
        ((TextView) sr.getChildAt(0)).setLetterSpacing(0f);
        LinearLayout.LayoutParams hp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp2.topMargin = dp(14);
        bc.addView(sr, hp2);
        subVolSeek = seek(800, Live.subVolPct, new OnSeek() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean u) {
                if (!u) return;
                Live.subVolPct = v;
                save();
                updateLabels();
            }
        });
        bc.addView(subVolSeek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        bc.addView(row(44, btn("−1", v -> addSubVol(-1)), btn("100%", v -> setSubVol(100)),
                btn("+1", v -> addSubVol(1)), btn("Max 800%", v -> setSubVol(800))));
        p.addView(bc, cardLp(8));

        LinearLayout avc = card();
        avc.addView(label("Seguivolume auto (mic)"));
        autoVolSw = sw("Volume sub da microfono", AutoVol.isEnabled(), (b, on) -> {
            if (autoVolUiGuard) return;
            onToggleAutoVol(on);
        });
        avc.addView(autoVolSw);
        TextView avHint = tv("Usa il microfono per alzare/abbassare il sub con il volume dell'auto", 12, false, MUTED);
        avc.addView(avHint);
        autoVolLbl = tv(AutoVol.statusLine(), 13, false, MUTED);
        autoVolLbl.setMaxLines(3);
        LinearLayout.LayoutParams avlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        avlp.topMargin = dp(4);
        avc.addView(autoVolLbl, avlp);
        Button bCalAv = btn("Fissa volume attuale come 100%", v -> {
            if (AutoVol.calibrateNow(this)) {
                shortToast(String.format(java.util.Locale.US, "Riferimento salvato: %.3f (100%%)", AutoVol.refRatio()));
            } else {
                shortToast("Fai suonare la musica prima di calibrare");
            }
            updateAutoVolUi();
        });
        bCalAv.setTextSize(13);
        Button bRstAv = btn("Ripristina 0.088", v -> {
            AutoVol.resetRef(this);
            shortToast("Riferimento ripristinato a 0.088");
            updateAutoVolUi();
        });
        bRstAv.setTextSize(13);
        LinearLayout avRow = new LinearLayout(this);
        avRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pCal = lp(42, 1.6f);
        LinearLayout.LayoutParams pRst = lp(42, 1f);
        pRst.leftMargin = dp(6);
        avRow.addView(bCalAv, pCal);
        avRow.addView(bRstAv, pRst);
        LinearLayout.LayoutParams avRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        avRowLp.topMargin = dp(8);
        avc.addView(avRow, avRowLp);
        p.addView(avc, cardLp(8));

        LinearLayout oc = card();
        oc.addView(label("Opzioni"));
        oc.addView(sw("Inverti fase sub (0° / 180°)", Live.invert, (b, v) -> { Live.invert = v; save(); }));
        oc.addView(sw("Tasti volume telefono", Live.followVol, (b, v) -> { Live.followVol = v; save(); }));
        oc.addView(tv("Segue solo i tasti volume del telefono (non usa il microfono)", 12, false, MUTED));
        p.addView(oc, cardLp(8));
        return scrollWrap(p);
    }

    // ---- scheda 3: Uscite ----
    private View buildUscite() {
        LinearLayout p = page();

        LinearLayout oc = card();
        oc.addView(label("Uscita sub"));
        String[] outs = {"Auto", "Jack 3,5 mm", "USB-C", "Wi-Fi (Mate 10)"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            outPills[i] = btn(outs[i], v -> { Live.subOut = idx; save(); updateWifiPanel(); updatePills(); });
        }
        LinearLayout o1 = row(46, outPills[0], outPills[1]);
        LinearLayout.LayoutParams o1p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        o1p.topMargin = dp(8);
        oc.addView(o1, o1p);
        LinearLayout o2 = row(46, outPills[2], outPills[3]);
        LinearLayout.LayoutParams o2p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        o2p.topMargin = dp(6);
        oc.addView(o2, o2p);
        p.addView(oc, cardLp(0));

        // 1.36: Android Auto
        LinearLayout ac = card();
        ac.addView(sw("Modalità Android Auto (sub attivo senza Bluetooth)", Live.forceAa, (b, on) -> {
            Live.forceAa = on; save();
            android.widget.Toast.makeText(this, on ? "Modalità Android Auto forzata: il sub USB-C suona anche senza Bluetooth" : "Modalità Android Auto automatica", android.widget.Toast.LENGTH_SHORT).show();
        }));
        TextView ah = label("Si attiva da sola quando Android Auto è connesso. Accendila se il sub resta muto con Android Auto: il sub suona su USB-C, Spotify e navigatore restano sull'auto, ritardo solo ≥ 0 ms.");
        ah.setTextSize(12);
        ac.addView(ah);
        p.addView(ac, cardLp(8));

        wifiPanel = card();
        wifiPanel.addView(label("Wi-Fi (Mate 10)"));
        wifiLbl = tv("", 14, false, WHITE);
        wifiLbl.setMaxLines(3);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wp.topMargin = dp(6);
        wifiPanel.addView(wifiLbl, wp);
        edIp = new EditText(this);
        edIp.setHint("IP manuale (vuoto = automatico)");
        edIp.setHintTextColor(MUTED);
        edIp.setInputType(InputType.TYPE_CLASS_PHONE);
        edIp.setImeOptions(EditorInfo.IME_ACTION_DONE);
        edIp.setSingleLine(true);
        edIp.setTextSize(15);
        edIp.setTextColor(WHITE);
        edIp.setBackground(shape(CARD2, BORDER, 10));
        edIp.setPadding(dp(12), 0, dp(12), 0);
        edIp.setText(Live.wifiIp == null ? "" : Live.wifiIp);
        edIp.setOnEditorActionListener((v, action, ev) -> {
            if (action == EditorInfo.IME_ACTION_DONE) { hideKeyboard(); return true; }
            return false;
        });
        edIp.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) { Live.wifiIp = e.toString().trim(); save(); }
        });
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        ep.topMargin = dp(6);
        wifiPanel.addView(edIp, ep);
        p.addView(wifiPanel, cardLp(8));

        LinearLayout sc = card();
        sc.addView(label("Sorgente"));
        srcPills[0] = btn("Normale", v -> setSource(0));
        srcPills[1] = btn("Sistema (motore)", v -> setSource(1));
        LinearLayout s1 = row(44, srcPills[0], srcPills[1]);
        LinearLayout.LayoutParams s1p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        s1p.topMargin = dp(8);
        sc.addView(s1, s1p);

        enginePanel = new LinearLayout(this);
        enginePanel.setOrientation(LinearLayout.VERTICAL);
        LinearLayout er = new LinearLayout(this);
        er.setOrientation(LinearLayout.HORIZONTAL);
        er.setGravity(Gravity.CENTER_VERTICAL);
        engLed = led(LED_X);
        er.addView(engLed, new LinearLayout.LayoutParams(dp(14), dp(14)));
        engStatus = tv("Motore: …", 15, true, WHITE);
        engStatus.setSingleLine(true);
        engStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams esp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        esp.leftMargin = dp(8);
        er.addView(engStatus, esp);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gp.topMargin = dp(8);
        enginePanel.addView(er, gp);
        engLine = tv(Live.engineStep, 13, false, MUTED);
        engLine.setSingleLine(true);
        engLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.leftMargin = dp(22);
        enginePanel.addView(engLine, elp);
        bAssocia = btn("1. Associa", v -> startPairing());
        bAvviaEng = btn("2. Avvia motore", v -> startEngine());
        bFermaEng = btn("Ferma motore", v -> stopEngine());
        LinearLayout e1 = row(44, bAssocia, bAvviaEng, bFermaEng);
        LinearLayout.LayoutParams e1p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        e1p.topMargin = dp(6);
        enginePanel.addView(e1, e1p);
        edCode = editNum("codice 6 cifre");
        edPort = editNum("porta (opz.)");
        LinearLayout e2 = row(44, edCode, edPort, btn("Associa a mano", v -> manualPair()));
        LinearLayout.LayoutParams e2p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        e2p.topMargin = dp(6);
        enginePanel.addView(e2, e2p);
        enginePanel.setVisibility(Live.source == 1 ? View.VISIBLE : View.GONE);
        sc.addView(enginePanel);
        p.addView(sc, cardLp(8));
        return scrollWrap(p);
    }

    private EditText editNum(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(MUTED);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setSingleLine(true);
        e.setTextSize(14);
        e.setTextColor(WHITE);
        e.setBackground(shape(CARD2, BORDER, 10));
        e.setPadding(dp(10), 0, dp(8), 0);
        return e;
    }

    private void setSource(int s) {
        if (Live.source != s && Live.running) toast("Ferma e riavvia per cambiare sorgente");
        Live.source = s;
        save();
        enginePanel.setVisibility(Live.source == 1 ? View.VISIBLE : View.GONE);
        updatePills();
    }

    private void updatePills() {
        for (int i = 0; i < 4; i++) if (outPills[i] != null) stylePill(outPills[i], Live.subOut == i);
        for (int i = 0; i < 2; i++) if (srcPills[i] != null) stylePill(srcPills[i], Live.source == i);
    }

    // ---- scheda 4: Debug (scorrevole) ----
    // 1.42: ogni scheda scorre, niente tasti tagliati sotto la barra
    private View scrollWrap(LinearLayout p) {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        p.setPadding(p.getPaddingLeft(), p.getPaddingTop(), p.getPaddingRight(), Math.max(p.getPaddingBottom(), dp(24)));
        sv.addView(p);
        return sv;
    }

    private View buildDebug() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout p = page();
        p.setPadding(dp(12), dp(8), dp(12), dp(24));
        sv.addView(p);

        // 1.34: CSV debug log
        LinearLayout lc = card();
        lc.addView(label("Log CSV"));
        LinearLayout lr = row(46, btn("CONDIVIDI LOG", v -> shareLog()), btn("AZZERA LOG", v -> {
            DebugLogger.clear();
            Toast.makeText(this, "Log azzerato", Toast.LENGTH_SHORT).show();
        }));
        LinearLayout.LayoutParams lrp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lrp.topMargin = dp(6);
        lc.addView(lr, lrp);
        logLbl = tv("", 13, false, MUTED);
        lc.addView(logLbl);
        p.addView(lc, cardLp(0));

        // 1.41: test microfono USB-C
        LinearLayout mc = card();
        mc.addView(label("Test microfono USB-C"));
        micBtn = btn("SPENTO", v -> toggleMic());
        LinearLayout.LayoutParams mbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        mbp.topMargin = dp(6);
        mc.addView(micBtn, mbp);
        micBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        micBar.setMax(100);
        LinearLayout.LayoutParams mbar = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14));
        mbar.topMargin = dp(8);
        mc.addView(micBar, mbar);
        micLbl = tv("Spento. Attacca la cuffietta con microfono all'adattatore USB-C e premi.", 12.5f, false, MUTED);
        micLbl.setTypeface(Typeface.MONOSPACE);
        mc.addView(micLbl);
        p.addView(mc, cardLp(8));

        LinearLayout st = card();
        st.addView(label("Stato"));
        status = tv("", 12.5f, false, WHITE);
        status.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stp.topMargin = dp(6);
        st.addView(status, stp);
        p.addView(st, cardLp(8));

        LinearLayout rc = card();
        rc.addView(label("Percorso della musica"));
        rc.addView(sw("Se la musica resta sulle cuffie con l'auto attiva, l'app manda lei la musica all'auto", Live.appSendsCar,
                (b, v) -> { Live.appSendsCar = v; save(); }));
        // "Riporta la musica sull'auto" resta qui, non in evidenza: sul Redmi 13C il pannello uscite fa crashare Impostazioni.
        LinearLayout rr = row(46, btn("Riporta la musica sull'auto", v -> {
            String r = Routes.forceBluetooth(this);
            Live.routeMsg = r;
            toast(r);
        }), btn("Impostazioni Bluetooth", v -> {
            try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); } catch (Exception e) { toast("Apri a mano le impostazioni Bluetooth"); }
        }));
        LinearLayout.LayoutParams rrp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrp.topMargin = dp(6);
        rc.addView(rr, rrp);
        routeLbl = tv("", 13, false, MUTED);
        rc.addView(routeLbl);
        p.addView(rc, cardLp(8));

        LinearLayout ec = card();
        ec.addView(label("Motore"));
        engLog = tv(Live.engineLog, 13, false, MUTED);
        engLog.setTypeface(Typeface.MONOSPACE);
        ec.addView(engLog);
        p.addView(ec, cardLp(8));

        LinearLayout ic = card();
        ic.addView(label("Info"));
        TextView info = tv("Sub Cuffie " + EngineClient.version(this) + " · build " + BuildStamp.STAMP
                + "\n\nLa musica (YouTube, Spotify…) va all'auto in Bluetooth; una copia della musica esce dalle cuffie (jack 3,5 mm o USB-C) o via Wi-Fi al Mate 10 per il subwoofer, con un ritardo regolabile per allinearla all'auto."
                + "\n\nVolume unico: regola insieme la copia sub e la copia auto mandata dall'app."
                + "\n\nRitardo: verso + si ritarda il sub, verso − si ritarda la copia auto (quando la manda l'app). Rifinisci con −1 / +1 ms."
                + "\n\nVolume sub: 100% è il livello originale, 800% il massimo. Volume Auto (BT): 100% originale, 400% massimo; vale solo se la copia Bluetooth la manda l'app."
                + "\n\nWi-Fi: accendi l'hotspot di questo telefono (o stessa rete Wi-Fi), collega il Mate 10 Pro e apri «Sub Ricevitore»."
                + "\n\nMotore: «Associa» una sola volta (Debug wireless › Associa con codice, poi notifica di Sub Cuffie › Inserisci codice). Dopo ogni riavvio del telefono premi «Avvia motore».", 13, false, MUTED);
        ic.addView(info);
        p.addView(ic, cardLp(8));
        return sv;
    }

    /** 1.34: shares subcuffie-debug.csv through FileProvider (WhatsApp, Telegram, Drive, File...). */
    private void shareLog() {
        try {
            java.io.File f = DebugLogger.file(this);
            if (!f.exists() || f.length() == 0) { toast("Log vuoto"); return; }
            android.net.Uri u = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
            Intent s = new Intent(Intent.ACTION_SEND);
            s.setType("text/csv");
            s.putExtra(Intent.EXTRA_STREAM, u);
            s.putExtra(Intent.EXTRA_SUBJECT, "Sub Cuffie " + BuildStamp.STAMP + " - log debug");
            s.setClipData(android.content.ClipData.newRawUri("log", u));
            s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(s, "Condividi log"));
        } catch (Exception e) {
            toast("Condivisione non riuscita: " + e.getMessage());
        }
    }

    // ---------- values ----------
    private void setMasterVol(int v) {
        MasterVol.set(this, v);   // 1.24: stessa logica, condivisa con Android Auto
        if (masterSeek != null && masterSeek.getProgress() != Live.masterVolPct) masterSeek.setProgress(Live.masterVolPct);
        save();
        updateLabels();
    }

    private void toggleMute() {
        MasterVol.toggleMute(this);
        if (masterSeek != null && masterSeek.getProgress() != Live.masterVolPct) masterSeek.setProgress(Live.masterVolPct);
        updateLabels();
    }

    private void setSubVol(int v) {
        Live.subVolPct = Math.max(0, Math.min(800, v));
        if (subVolSeek != null) subVolSeek.setProgress(Live.subVolPct);
        save();
        updateLabels();
    }

    private void setCarVol(int v) {
        Live.carVolPct = Math.max(0, Math.min(400, v));
        if (carVolSeek != null && carVolSeek.getProgress() != Live.carVolPct) carVolSeek.setProgress(Live.carVolPct);
        save();
        updateLabels();
    }

    private void addSubVol(int d) { setSubVol(Live.subVolPct + d); }

    private void addDelay(int d) {
        Live.delayMs = Math.max(-2000, Math.min(2000, Live.delayMs + d));
        Live.delayChangedMs = SystemClock.elapsedRealtime();
        Live.delayDirty = true;
        delaySeek.setProgress((Live.delayMs + 2000) / 5);
        save();
        updateDelay();
    }

    private void onCalibClick() {
        if (Live.calibRunning) {
            AutoCalib.requestCancel();
            updateCalibUi();
            return;
        }
        if (!Live.running) {
            Live.calibOk = -1;
            Live.calibStatus = "Avvia prima l'app con Bluetooth e sub collegati";
            updateCalibUi();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingCalib = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_CALIB_MIC);
            return;
        }
        AutoCalib.requestStart();
        updateCalibUi();
    }

    private void updateCalibUi() {
        if (calibBtn != null) {
            if (Live.calibRunning) {
                calibBtn.setText("ANNULLA CALIBRAZIONE");
                calibBtn.setBackground(shape(0xFF332611, AMBER, 12));
                calibBtn.setTextColor(AMBER);
            } else {
                calibBtn.setText("AUTOCALIBRA");
                calibBtn.setBackground(shape(0xFF142B2C, ACCENT, 12));
                calibBtn.setTextColor(ACCENT);
            }
        }
        if (calibLbl != null) {
            String st = Live.calibStatus == null ? "" : Live.calibStatus;
            if (st.isEmpty()) {
                calibLbl.setVisibility(View.GONE);
            } else {
                calibLbl.setVisibility(View.VISIBLE);
                calibLbl.setText(st);
                int col = Live.calibRunning ? AMBER : (Live.calibOk == 1 ? OK : Live.calibOk == -1 ? DANGER : MUTED);
                calibLbl.setTextColor(col);
            }
        }
        if (delaySeek != null) {
            int want = (Live.delayMs + 2000) / 5;
            if (Math.abs(delaySeek.getProgress() - want) > 0 && !delaySeek.isPressed()) {
                delaySeek.setProgress(want);
            }
            updateDelay();
        }
    }

    private void updateLabels() {
        if (subVolLbl != null) subVolLbl.setText(Live.subVolPct + "%");
        if (carVolLbl != null) carVolLbl.setText(Live.carVolPct + "%");
        if (masterLbl != null) masterLbl.setText(Live.masterVolPct + "%");
        if (masterSeek != null && masterSeek.getProgress() != Live.masterVolPct) masterSeek.setProgress(Live.masterVolPct);   // 1.24: cambi da Android Auto
        if (muteBtn != null) {
            // 1.24: Muto rosso, ben visibile; rosso pieno quando e' in muto
            boolean m = Live.masterVolPct == 0;
            muteBtn.setText(m ? "RIATTIVA" : "MUTO");
            muteBtn.setBackground(m ? shape(0xFFDC2626, 0xFFFF6B6B, 12) : shape(0xFF3A1D22, 0xFFEF4444, 12));
            muteBtn.setTextColor(m ? WHITE : 0xFFFF6B6B);
        }
    }

    private void updateDelay() {
        int d = Live.delayMs;
        delayLbl.setText((d > 0 ? "+" : d < 0 ? "−" : "") + Math.abs(d) + " ms");
    }

    private void updateHeader() {
        long now = SystemClock.elapsedRealtime();
        if (audioPending == 1 && Live.running) { audioPending = 0; unbusy(startBtn); toast("✔ Audio avviato"); }
        else if (audioPending == 2 && !Live.running) { audioPending = 0; unbusy(startBtn); shortToast("Audio fermato"); }
        else if (audioPending == 3 && realignRestartSent && Live.running) {
            audioPending = 0; realignRestartSent = false;
            unbusy(realignBtn);
            if (startBtn != null) startBtn.setEnabled(true);
            shortToast("✔ Motore riallineato");
        }
        else if (audioPending != 0 && now - audioPendingAt > 12000) {
            int was = audioPending;
            audioPending = 0; realignRestartSent = false;
            unbusy(startBtn); unbusy(realignBtn);
            if (startBtn != null) startBtn.setEnabled(true);
            toast(was == 3 ? "✘ Riallineamento non riuscito"
                    : was == 1 ? "✘ Avvio audio non riuscito" + (Live.lastError.isEmpty() ? "" : ": " + Live.lastError)
                    : "✘ Arresto non confermato");
        }
        if (audioPending != 0) {
            stateTxt.setText(audioPending == 3 ? "Riallineamento…" : audioPending == 1 ? "Avvio audio…" : "Arresto audio…");
            setLed(stateDot, LED_A);
            return;
        }
        if (Live.running) {
            String out;
            if (Live.subOut == 3 || Live.wifiActive) out = "Wi-Fi";
            else if (Live.subOut == 1) out = "Jack";
            else if (Live.subOut == 2) out = "USB-C";
            else {
                String r = Live.subRouted == null ? "" : Live.subRouted.toLowerCase();
                out = r.contains("usb") ? "USB-C" : r.contains("jack") || r.contains("3,5") || r.contains("3.5") ? "Jack" : "Auto";
            }
            stateTxt.setText(Live.state == 8 ? "ATTIVO · AA + USB-C" : "ATTIVO · " + out);
            setLed(stateDot, LED_G);
            startBtn.setText("FERMA");
            startBtn.setBackground(shape(0xFF3A1D22, DANGER, 12));
            startBtn.setTextColor(DANGER);
            if (realignBtn != null) {
                realignBtn.setAlpha(1f);
                realignBtn.setBackground(shape(0xFF142B2C, ACCENT, 12));
                realignBtn.setTextColor(ACCENT);
            }
        } else {
            boolean err = Live.lastError != null && !Live.lastError.isEmpty();
            stateTxt.setText(err ? "ERRORE · FERMO" : "FERMO");
            setLed(stateDot, err ? LED_R : LED_X);
            startBtn.setText("AVVIA");
            startBtn.setBackground(shape(ACCENT, 0, 12));
            startBtn.setTextColor(ON_ACCENT);
            if (realignBtn != null) {
                realignBtn.setAlpha(0.55f);
                realignBtn.setBackground(shape(CARD2, BORDER, 12));
                realignBtn.setTextColor(MUTED);
            }
        }
    }

    private void audioBusy(int kind, String toastTxt) {
        audioPending = kind; audioPendingAt = SystemClock.elapsedRealtime();
        shortToast(toastTxt);
        busy(startBtn, kind == 1 ? "AVVIO..." : "FERMO...");
        updateHeader();
    }
    private void audioFail(String msg) {
        audioPending = 0; unbusy(startBtn);
        Live.lastError = msg;
        toast("✘ " + msg);
        updateHeader();
    }

    private static String stateText(int st) {
        switch (st) {
            case 1: return "Originale → auto (Bluetooth), copia ritardata → cuffie/sub";
            case 2: return "Originale sulle cuffie (abbassato al minimo): l'app manda una copia → auto (flusso sveglia) + copia → cuffie/sub";
            case 3: return "Nessuna cuffia collegata: l'app non manda copie";
            case 4: return "Originale sulle cuffie, l'auto NON riceve niente: copia sub in pausa (niente eco)";
            case 5: return "Originale sull'altoparlante o altrove (non sull'auto): copia → cuffie/sub";
            case 6: return "Originale sulle cuffie: sto riattivando l'auto come uscita (copia sub in pausa)";
            case 7: return Live.wifiActive ? "Originale deviato all'app (qualità piena): copia → cassa Bluetooth (ritardabile) + copia → Wi-Fi (Mate 10)"
                    : "Originale deviato all'app (qualità piena): copia → cassa Bluetooth (ritardabile) + copia → cuffie/sub";
            case 8: return "Android Auto + sub USB-C: musica e navigatore diretti sull'auto via Android Auto, copia → sub USB-C (niente Bluetooth)";
            default: return "-";
        }
    }

    private static String ok(int m) { return m == 1 ? " ✔" : m == -1 ? " ✘" : ""; }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateHeader();
            StringBuilder sb = new StringBuilder();
            sb.append("Volume unico: ").append(Live.masterVolPct).append("%\n");
            if (Live.running) {
                int lv = Math.round(Live.level * 20);
                StringBuilder bar = new StringBuilder();
                for (int i = 0; i < 20; i++) bar.append(i < lv ? '█' : '·');
                sb.append("Cattura: ATTIVA (").append(Live.sysRunning ? (Live.hq ? "Sistema 48 kHz stereo, originale deviato" : "Sistema 16 kHz") : "Normale " + Live.rate + " Hz").append(")\n");
                sb.append("Livello: ").append(bar).append('\n');
                sb.append("Modo: ").append(stateText(Live.state)).append('\n');
                sb.append("Android Auto: ").append(Live.aaWhy.isEmpty() ? "non rilevato" : "rilevato (" + Live.aaWhy + ")")
                        .append(Live.forceAa ? " · modalità forzata" : "").append(Live.aaMode ? " · MODALITÀ AA ATTIVA" : "").append('\n');
                sb.append("Originale (YouTube/Spotify) suona su: ").append(Live.origDev).append(" (").append(Live.origHow).append(")\n");
                sb.append("Auto come uscita audio: ").append(Live.btDev)
                        .append("nessuno".equals(Live.btDev) ? " (Android l'ha disattivata per la musica)" : "").append('\n');
                sb.append("All'auto arriva: ").append(Live.carGets).append('\n');
                if (!Live.engineRoute.isEmpty()) sb.append("Motore: ").append(Live.engineRoute).append('\n');
                sb.append("Uscite viste: ").append(Live.outputs).append('\n');
                if (!"-".equals(Live.mrBt)) sb.append("Bluetooth visto da MediaRouter: ").append(Live.mrBt).append('\n');
                sb.append("Copia auto: ").append(Live.carState).append('\n');
                sb.append("Copia sub chiesta: ").append(Live.subReq).append('\n');
                sb.append("Copia sub va su: ").append(Live.subRouted).append(ok(Live.subMatch)).append(Live.subMuted ? " (IN PAUSA)" : "").append('\n');
                if (Live.carActive) {
                    sb.append("Copia auto chiesta: ").append(Live.carReq).append('\n');
                    sb.append("Copia auto va su: ").append(Live.carRouted).append(ok(Live.carMatch)).append(Live.carMuted ? " (IN PAUSA)" : "").append('\n');
                    int clv = Math.round(Live.carLevel * 10);
                    StringBuilder cb = new StringBuilder();
                    for (int i = 0; i < 10; i++) cb.append(i < clv ? '█' : '·');
                    sb.append("Copia auto: flusso ").append(Live.carStream).append(", volume app ").append(Live.carVolPct).append("%, volume sveglia ")
                            .append(Live.alarmVol < 0 ? "?" : Live.alarmVol + "/" + Live.alarmVolMax).append(", livello ").append(cb).append('\n');
                    sb.append("Originale sulle cuffie: ").append(Live.origLowered ? "abbassato al minimo" : "non abbassato").append('\n');
                }
                sb.append("Ritardo applicato: sub ").append(Live.subDelayApplied).append(" ms");
                if (Live.carActive) sb.append(", auto ").append(Live.carDelayApplied).append(" ms");
                sb.append('\n');
                if (Live.musicVol >= 0) sb.append("Volume musica del telefono: ").append(Live.musicVol).append("/").append(Live.musicVolMax).append('\n');
                sb.append("Volume sub: ").append(Live.subVolPct).append("%\n");
                sb.append("Buffer uscita: sub ").append(Live.subOutMs < 0 ? "?" : Live.subOutMs + " ms");
                if (Live.carActive) sb.append(", auto ").append(Live.carOutMs < 0 ? "?" : Live.carOutMs + " ms");
                sb.append(" · scarti ").append(Live.drops).append(" · underrun ").append(Live.underruns);
                sb.append('\n').append("Spostamenti dell'originale cuffie↔Bluetooth: ").append(Live.origFlips)
                        .append(" · audio sub perso: ").append(Live.subLostMs).append(" ms");
                if (Live.carActive && !Live.carSync.isEmpty()) sb.append('\n').append(Live.carSync);   // 1.26/1.27
                if (Live.calibStatus != null && !Live.calibStatus.isEmpty()) sb.append("\nAutocalibrazione: ").append(Live.calibStatus);
                if (Live.calibLog != null && !Live.calibLog.isEmpty()) sb.append("\nAutocalibrazione mic: ").append(Live.calibLog);   // 1.28
                if (Live.wifiActive) sb.append("\nRiallineamenti orario pacchetti Wi-Fi: ").append(WifiLink.resyncs);
                if (!Live.note.isEmpty()) sb.append("\n⚠ ").append(Live.note);
            } else {
                sb.append("Cattura: ferma");
            }
            if (!Live.lastError.isEmpty()) sb.append("\n✘ ").append(Live.lastError);
            status.setText(sb.toString());
            if (wifiLbl != null) {
                if (!Live.running && Live.subOut == 3) WifiLink.ensureOpen();
                if (Live.subOut == 3) {
                    String w = WifiLink.statusText();
                    if (Live.running && Live.wifiActive) w += "\nPacchetti inviati: " + WifiLink.sent + (WifiLink.sendErrors > 0 ? " · errori " + WifiLink.sendErrors : "");
                    wifiLbl.setText(w);
                } else {
                    wifiLbl.setText("Uscita sub non in Wi-Fi: scegli «Wi-Fi (Mate 10)» qui sopra.");
                }
            }
            routeLbl.setText(Live.routeMsg);
            updateMicUi();   // 1.41
            updateMicDiscUi();   // 1.46
            updateAutoVolUi();   // 1.43
            updateMicSyncUi();   // 1.44
            if (logLbl != null) {
                long sz = DebugLogger.file(MainActivity.this).length();
                logLbl.setText("Log CSV: " + DebugLogger.rowCount() + " righe (" + (sz + 1023) / 1024 + " KB)");
            }
            updateLabels();
            updateCalibUi();
            if (Live.source == 1) {
                pingEngineAsync();
                engStatus.setText("Motore: " + Live.engineStatus);
                updateEngineLed();
            }
            h.postDelayed(this, 300);
        }
    };

    // ---------- start / stop ----------
    private void start() {
        Live.lastError = "";
        audioBusy(1, "Avvio audio...");
        if (Live.source == 1) {
            new Thread(() -> {
                String p = EngineClient.ping(this);
                h.post(() -> {
                    if (p == null) { audioFail("Il motore non è attivo: premi «Avvia motore» (e prima «Associa», la prima volta)."); return; }
                    startForegroundService(new Intent(this, SubService.class).putExtra("system", true));
                });
            }).start();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            audioFail("Concedi il permesso microfono (serve per la cattura audio) e premi di nuovo Avvia.");
            return;
        }
        try {
            MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
            startActivityForResult(m.createScreenCaptureIntent(), REQ_PROJ);
        } catch (Exception e) {
            audioFail("Impossibile chiedere il permesso di cattura: " + e.getMessage());
        }
    }

    private void stop() {
        audioBusy(2, "Arresto audio...");
        startService(new Intent(this, SubService.class).setAction(SubService.ACTION_STOP));
    }

    /** 1.44: arresto e riavvio pulito del motore audio + reset offset/riferimento MicSync. */
    private void realign() {
        if (audioPending != 0) return;
        if (!Live.running) { shortToast("Avvia prima Sub Cuffie"); return; }
        MicSync.resetForRealign();
        Live.calibratedDiffMs = Integer.MIN_VALUE;   // 1.55: let wiredSync re-lock cleanly after restart
        Prefs.save(this);
        DebugLogger.event("REALIGN", "riallineamento rapido motore");
        audioPending = 3;
        audioPendingAt = SystemClock.elapsedRealtime();
        realignRestartSent = false;
        busy(realignBtn, "RIALLINEO…");
        if (startBtn != null) startBtn.setEnabled(false);
        shortToast("Riallineamento motore…");
        updateHeader();
        updateMicSyncUi();
        startService(new Intent(this, SubService.class).setAction(SubService.ACTION_STOP));
        new Thread(() -> {
            long t0 = SystemClock.elapsedRealtime();
            while (Live.running && SystemClock.elapsedRealtime() - t0 < 4000) {
                try { Thread.sleep(80); } catch (InterruptedException ignored) { break; }
            }
            try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            if (Live.source == 1) {
                String p = EngineClient.ping(this);
                h.post(() -> {
                    if (audioPending != 3) return;
                    if (p == null) {
                        audioPending = 0; realignRestartSent = false;
                        unbusy(realignBtn);
                        if (startBtn != null) startBtn.setEnabled(true);
                        audioFail("Il motore non è attivo: premi «Avvia motore»");
                        return;
                    }
                    realignRestartSent = true;
                    startForegroundService(new Intent(this, SubService.class).putExtra("system", true));
                });
            } else {
                h.post(() -> {
                    if (audioPending != 3) return;
                    audioPending = 0; realignRestartSent = false;
                    unbusy(realignBtn);
                    if (startBtn != null) startBtn.setEnabled(true);
                    start();
                });
            }
        }, "sub-realign").start();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PROJ) {
            if (res == RESULT_OK && data != null)
                startForegroundService(new Intent(this, SubService.class).putExtra("code", res).putExtra("data", data));
            else audioFail("Permesso di cattura negato");
        }
    }

    // ---- 1.41: test microfono USB-C ----
    private Button micBtn;
    private android.widget.ProgressBar micBar;
    private TextView micLbl;
    private static final int REQ_MIC_TEST = 41;

    // ---- 1.43: seguivolume automatico (mic USB-C) ----
    private Switch autoVolSw;
    private TextView autoVolLbl;
    private boolean autoVolUiGuard = false;
    private static final int REQ_AUTO_VOL = 42;

    // ---- 1.47: blocco rapido del solo volume dinamico da microfono (non tocca Auto-sync deriva) ----
    private Button micDiscBtn;
    private TextView micConnLbl;

    private void toggleMicVolBlock() {
        boolean nextEnabled = !AutoVol.isEnabled();
        onToggleAutoVol(nextEnabled);
        if (AutoVol.isEnabled() == nextEnabled) {
            shortToast(nextEnabled
                    ? "Volume dinamico (mic) attivo"
                    : "Volume dinamico bloccato (sub fisso 100%)");
        }
    }

    private void updateMicDiscUi() {
        if (micDiscBtn == null || micConnLbl == null) return;
        boolean on = AutoVol.isEnabled();
        if (!on) {
            micConnLbl.setText("● BLOCCATO — sub fisso 100%");
            micConnLbl.setTextColor(DANGER);
            micDiscBtn.setText("VOLUME DINAMICO BLOCCATO — TOCCA PER ATTIVARE");
            micDiscBtn.setBackground(shape(ACCENT, 0, 12));
            micDiscBtn.setTextColor(ON_ACCENT);
        } else {
            if (AutoVol.isActive()) {
                micConnLbl.setText("● ATTIVO");
                micConnLbl.setTextColor(OK);
            } else {
                micConnLbl.setText("● ATTIVO (pronto)");
                micConnLbl.setTextColor(AMBER);
            }
            micDiscBtn.setText("BLOCCA VOLUME DINAMICO (MIC)");
            micDiscBtn.setBackground(shape(0xFF4A1D1D, LED_R, 12));
            micDiscBtn.setTextColor(WHITE);
        }
    }

    // ---- 1.44: auto-sync deriva (mic USB-C condiviso) ----
    private Switch micSyncSw;
    private TextView micSyncLbl;
    private boolean micSyncUiGuard = false;
    private static final int REQ_MIC_SYNC = 43;

    private void onToggleMicSync(boolean on) {
        if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micSyncUiGuard = true;
            if (micSyncSw != null) micSyncSw.setChecked(false);
            micSyncUiGuard = false;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC_SYNC);
            return;
        }
        MicSync.setEnabled(this, on);
        updateMicSyncUi();
        updateAutoVolUi();
        updateMicUi();
    }

    private static String fmtSignedMs(int v) {
        return (v > 0 ? "+" : v < 0 ? "−" : "") + Math.abs(v) + " ms";
    }

    /** 1.50: applica in un tap il ritardo consigliato dal microfono e fissa il riferimento MicSync. */
    private void applyRecommendedSyncDelay() {
        int rec = lastRecDelayMs;
        if (rec == Integer.MIN_VALUE) {
            shortToast("Attendi un aggancio microfono valido");
            return;
        }
        int clamped = Math.max(-2000, Math.min(2000, rec));
        if (Live.state == 8 && !Live.wifiActive) clamped = Math.max(0, clamped);
        Live.delayMs = clamped;
        Live.delayChangedMs = SystemClock.elapsedRealtime();
        Live.delayDirty = true;
        if (delaySeek != null) delaySeek.setProgress((Live.delayMs + 2000) / 5);
        save();
        updateDelay();
        MicSync.lockCurrentAsRef();
        shortToast("Ritardo impostato a " + fmtSignedMs(Live.delayMs));
        updateMicSyncUi();
    }

    private void updateMicSyncUi() {
        if (micSyncLbl != null) {
            micSyncLbl.setText(MicSync.statusLine());
            micSyncLbl.setTextColor(MicSync.isEnabled() && Live.running ? WHITE : MUTED);
        }
        if (micSyncSw != null && micSyncSw.isChecked() != MicSync.isEnabled()) {
            micSyncUiGuard = true;
            micSyncSw.setChecked(MicSync.isEnabled());
            micSyncUiGuard = false;
        }
        updateSyncOffsetUi();
    }

    /** 1.50: aggiorna il riquadro live "Scarto sync (mic)" in Volumi e la riga compatta in Controllo. */
    private void updateSyncOffsetUi() {
        if (syncVolMainLbl == null) return;
        boolean active = Live.running && MicSync.isEnabled();
        if (!active) {
            lastRecDelayMs = Integer.MIN_VALUE;
            if (syncBadgeLbl != null) { syncBadgeLbl.setText("SPENTO"); syncBadgeLbl.setTextColor(MUTED); }
            syncVolMainLbl.setText("Non attivo · avvia motore e Auto-sync mic");
            syncVolMainLbl.setTextColor(MUTED);
            if (syncVolSubLbl != null) syncVolSubLbl.setVisibility(View.GONE);
            if (syncVolRecLbl != null) syncVolRecLbl.setVisibility(View.GONE);
            if (syncApplyBtn != null) syncApplyBtn.setVisibility(View.GONE);
            if (syncCtrlLbl != null) syncCtrlLbl.setVisibility(View.GONE);
            if (syncCtrlApplyBtn != null) syncCtrlApplyBtn.setVisibility(View.GONE);
            return;
        }
        if (!MicSync.isActiveForState()) {   // 1.57: auto-sync mic spento su Bluetooth
            lastRecDelayMs = Integer.MIN_VALUE;
            if (syncBadgeLbl != null) { syncBadgeLbl.setText("BT"); syncBadgeLbl.setTextColor(MUTED); }
            syncVolMainLbl.setText("Spento su Bluetooth · attivo su C-HR (Android Auto)");
            syncVolMainLbl.setTextColor(MUTED);
            if (syncVolSubLbl != null) syncVolSubLbl.setVisibility(View.GONE);
            if (syncVolRecLbl != null) syncVolRecLbl.setVisibility(View.GONE);
            if (syncApplyBtn != null) syncApplyBtn.setVisibility(View.GONE);
            if (syncCtrlLbl != null) syncCtrlLbl.setVisibility(View.GONE);
            if (syncCtrlApplyBtn != null) syncCtrlApplyBtn.setVisibility(View.GONE);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        int lagMs = Live.micLagMs;
        boolean locked = Live.micSyncLocked && lagMs > 0 && (now - Live.micLagAtMs) <= 15000L;
        if (!locked) {
            lastRecDelayMs = Integer.MIN_VALUE;
            if (syncBadgeLbl != null) { syncBadgeLbl.setText("ATTESA"); syncBadgeLbl.setTextColor(AMBER); }
            syncVolMainLbl.setText("In attesa di aggancio microfono…");
            syncVolMainLbl.setTextColor(AMBER);
            if (syncVolSubLbl != null) syncVolSubLbl.setVisibility(View.GONE);
            if (syncVolRecLbl != null) syncVolRecLbl.setVisibility(View.GONE);
            if (syncApplyBtn != null) syncApplyBtn.setVisibility(View.GONE);
            if (syncCtrlLbl != null) {
                syncCtrlLbl.setVisibility(View.VISIBLE);
                syncCtrlLbl.setText("Mic: in attesa di aggancio…");
                syncCtrlLbl.setTextColor(MUTED);
            }
            if (syncCtrlApplyBtn != null) syncCtrlApplyBtn.setVisibility(View.GONE);
            return;
        }
        int subOut = Live.subOutMs;
        if (Live.wifiActive || subOut < 0) {
            lastRecDelayMs = Integer.MIN_VALUE;
            if (syncBadgeLbl != null) { syncBadgeLbl.setText("AUTO " + lagMs + " ms"); syncBadgeLbl.setTextColor(AMBER); }
            syncVolMainLbl.setText("Auto " + lagMs + " ms · attesa misura buffer sub…");
            syncVolMainLbl.setTextColor(AMBER);
            if (syncVolSubLbl != null) syncVolSubLbl.setVisibility(View.GONE);
            if (syncVolRecLbl != null) syncVolRecLbl.setVisibility(View.GONE);
            if (syncApplyBtn != null) syncApplyBtn.setVisibility(View.GONE);
            if (syncCtrlLbl != null) {
                syncCtrlLbl.setVisibility(View.VISIBLE);
                syncCtrlLbl.setText("Mic: Auto " + lagMs + " ms · buffer sub n/d");
                syncCtrlLbl.setTextColor(MUTED);
            }
            if (syncCtrlApplyBtn != null) syncCtrlApplyBtn.setVisibility(View.GONE);
            return;
        }
        // Formula verificata su SubService: subOutMs e' solo il buffer AudioTrack; subDelayApplied e' il DelayLine.
        int subApplied = Live.subDelayApplied;
        int subTotalMs = subOut + subApplied;
        int scartoMs = lagMs - subTotalMs; // >0 = sub in anticipo sull'auto; <0 = sub in ritardo sull'auto
        boolean isAa = Live.state == 8 && !Live.wifiActive;
        int recDelay = isAa
                ? Math.max(0, Math.min(2000, lagMs - subOut))
                : Math.max(-2000, Math.min(2000, Live.delayMs + MicSync.offsetMs() + scartoMs));
        lastRecDelayMs = recDelay;
        boolean inSync = Math.abs(scartoMs) <= 5;
        String mainTxt;
        int mainCol;
        if (inSync) {
            mainTxt = "In sincro (" + (scartoMs == 0 ? "0 ms" : "±" + Math.abs(scartoMs) + " ms") + ")";
            mainCol = OK;
        } else if (scartoMs > 0) {
            mainTxt = "Sub in anticipo di +" + scartoMs + " ms";
            mainCol = AMBER;
        } else {
            mainTxt = "Sub in ritardo di −" + Math.abs(scartoMs) + " ms";
            mainCol = AMBER;
        }
        if (syncBadgeLbl != null) {
            syncBadgeLbl.setText(inSync ? "IN SINCRO" : fmtSignedMs(scartoMs));
            syncBadgeLbl.setTextColor(mainCol);
        }
        syncVolMainLbl.setText(mainTxt);
        syncVolMainLbl.setTextColor(mainCol);
        if (syncVolSubLbl != null) {
            syncVolSubLbl.setVisibility(View.VISIBLE);
            syncVolSubLbl.setText("Auto " + lagMs + " ms · Sub " + subTotalMs + " ms (buf " + subOut + " + rit " + subApplied + ")");
        }
        if (syncVolRecLbl != null) {
            syncVolRecLbl.setVisibility(View.VISIBLE);
            syncVolRecLbl.setText("Ritardo consigliato: " + fmtSignedMs(recDelay));
            syncVolRecLbl.setTextColor(inSync ? OK : ACCENT);
        }
        boolean showApply = !inSync || recDelay != Live.delayMs;
        if (syncApplyBtn != null) {
            syncApplyBtn.setVisibility(View.VISIBLE);
            syncApplyBtn.setEnabled(showApply);
            syncApplyBtn.setAlpha(showApply ? 1f : 0.45f);
        }
        if (syncCtrlLbl != null) {
            syncCtrlLbl.setVisibility(View.VISIBLE);
            if (inSync) {
                syncCtrlLbl.setText("Mic: In sincro (" + (scartoMs == 0 ? "0 ms" : "±" + Math.abs(scartoMs) + " ms") + ") · Auto " + lagMs + " · Sub " + subTotalMs);
                syncCtrlLbl.setTextColor(OK);
            } else {
                syncCtrlLbl.setText("Mic: " + (scartoMs > 0 ? "Sub anticipo +" + scartoMs : "Sub ritardo −" + Math.abs(scartoMs)) + " ms · Consigliato " + fmtSignedMs(recDelay));
                syncCtrlLbl.setTextColor(AMBER);
            }
        }
        if (syncCtrlApplyBtn != null) {
            syncCtrlApplyBtn.setVisibility(showApply ? View.VISIBLE : View.GONE);
        }
    }

    private void onToggleAutoVol(boolean on) {
        if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            autoVolUiGuard = true;
            if (autoVolSw != null) autoVolSw.setChecked(false);
            autoVolUiGuard = false;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUTO_VOL);
            return;
        }
        AutoVol.setEnabled(this, on);
        updateMicDiscUi();
        updateAutoVolUi();
        updateMicUi();
    }

    private void updateAutoVolUi() {
        if (autoVolLbl == null) return;
        autoVolLbl.setText(AutoVol.statusLine());
        autoVolLbl.setTextColor(AutoVol.isActive() ? WHITE : MUTED);
        if (autoVolSw != null && autoVolSw.isChecked() != AutoVol.isEnabled()) {
            autoVolUiGuard = true;
            autoVolSw.setChecked(AutoVol.isEnabled());
            autoVolUiGuard = false;
        }
    }

    private void toggleMic() {
        if (UsbMicTest.active) {
            UsbMicTest.stop();
            AutoVol.syncWithService(this, Live.running);
            MicSync.syncWithService(this, Live.running);
            updateMicUi();
            updateAutoVolUi();
            updateMicSyncUi();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC_TEST);
            return;
        }
        MicSync.stopWorker();
        AutoVol.stop();
        UsbMicTest.start(this);
        updateMicUi();
        updateAutoVolUi();
        updateMicSyncUi();
    }

    private void updateMicUi() {
        if (micBtn == null) return;
        boolean on = UsbMicTest.active;
        micBtn.setText(on ? "ATTIVO (tocca per spegnere)" : "SPENTO (tocca per attivare)");
        int lvl = UsbMicTest.midRms <= 0 ? 0 : (int) Math.min(100, 20 * Math.log10(UsbMicTest.midRms) * 100 / 90.3);
        micBar.setProgress(on ? lvl : 0);
        StringBuilder t = new StringBuilder();
        if (on) {
            t.append("Mic: ").append(UsbMicTest.devName).append(UsbMicTest.usbFound ? " · USB/cablato trovato" : " · NESSUN mic USB: uso mic predefinito");
            t.append("\nRMS ").append(UsbMicTest.rawRms).append(" · Medi >500 Hz ").append(UsbMicTest.midRms)
             .append(" · Rapporto/Spotify ").append(UsbMicTest.ratio()).append(" (in ").append(Live.inRms).append(")");
            if (UsbMicTest.rawRms == 0 && UsbMicTest.zeroReads > 0) t.append("\n0 — microfono muto o bloccato da Android Auto (letture a zero: ").append(UsbMicTest.zeroReads).append(")");
            else if (!UsbMicTest.lastError.isEmpty()) t.append("\nErrore: ").append(UsbMicTest.lastError);
            else t.append("\nOK, letture a zero: ").append(UsbMicTest.zeroReads);
        } else {
            t.append(UsbMicTest.lastError.isEmpty() ? "Spento." : "Errore: " + UsbMicTest.lastError);
        }
        if (!UsbMicTest.devices.isEmpty()) t.append("\nIngressi visti: ").append(UsbMicTest.devices);
        micLbl.setText(t.toString());
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_MIC_TEST) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                MicSync.stopWorker();
                AutoVol.stop();
                UsbMicTest.start(this);
            } else toast("Permesso microfono negato");
            updateMicUi();
            updateAutoVolUi();
            updateMicSyncUi();
        }
        if (req == REQ_AUTO_VOL) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                AutoVol.setEnabled(this, true);
            } else {
                AutoVol.setEnabled(this, false);
                toast("Permesso microfono negato");
            }
            updateMicDiscUi();
            updateAutoVolUi();
            updateMicUi();
        }
        if (req == REQ_MIC_SYNC) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                MicSync.setEnabled(this, true);
            } else {
                MicSync.setEnabled(this, false);
                toast("Permesso microfono negato");
            }
            updateMicSyncUi();
            updateAutoVolUi();
            updateMicUi();
        }
        if (req == REQ_CALIB_MIC && pendingCalib) {
            pendingCalib = false;
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                if (Live.running) AutoCalib.requestStart();
                else AutoCalib.fail("Avvia prima l'app con Bluetooth e sub collegati");
            } else {
                AutoCalib.fail("Permesso microfono negato: serve per l'autocalibrazione");
            }
            updateCalibUi();
        }
    }

    // ---------- engine (wireless debugging) ----------
    private void startPairing() {
        shortToast("Associazione: apro Debug wireless...");
        busy(bAssocia, "ASSOCIO...");
        assocAt = SystemClock.elapsedRealtime();
        h.postDelayed(() -> { if (!Live.pairBusy) unbusy(bAssocia); }, 1500);
        Live.engineErr = false;
        Live.engineStep = "Apri «Associa con codice» e scrivi le 6 cifre nella notifica";
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 3);
            toast("Serve il permesso Notifiche per scrivere il codice dalla tendina. Concedilo e premi di nuovo «Associa».");
            return;
        }
        getSystemService(NotificationManager.class).notify(Notif.ID_PAIR,
                Notif.pairing(this, "Apri «Associa dispositivo con codice di associazione», poi tocca «Inserisci codice» e scrivi le 6 cifre.", true));
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("Apri a mano: Impostazioni › Impostazioni aggiuntive › Opzioni sviluppatore › Debug wireless");
        }
    }

    private void manualPair() {
        String code = edCode.getText().toString().trim();
        int port;
        try { port = Integer.parseInt(edPort.getText().toString().trim()); } catch (Exception e) { port = -1; }
        if (code.length() != 6) { toast("Il codice deve avere 6 cifre"); return; }
        final int fp = port;
        engLog.setText("Associazione in corso…");
        shortToast("Associazione in corso...");
        busy(bAssocia, "ASSOCIO...");
        Live.pairBusy = true; Live.engineErr = false; Live.engineStep = "Associazione in corso…";
        new Thread(() -> {
            String r = Elevation.pair(this, code, fp);
            Live.engineLog = r;
            boolean ok = r.startsWith("✔");
            Live.pairBusy = false; Live.engineErr = !ok;
            Live.engineStep = ok ? "Associato ✔ — ora premi «Avvia motore»" : "Errore: " + firstLine(r);
            h.post(() -> { engLog.setText(r); unbusy(bAssocia); toast(ok ? "✔ Associazione riuscita" : "✘ Associazione fallita"); updateEngineLed(); });
        }).start();
    }

    private void startEngine() {
        if (Live.engineBusy) { shortToast("Avvio motore già in corso..."); return; }
        engLog.setText("Avvio del motore… (fino a 50 s)");
        shortToast("Avvio motore in corso...");
        busy(bAvviaEng, "AVVIO...");
        Live.engineBusy = true; Live.engineErr = false; Live.engineStep = "Avvio motore…";
        updateEngineLed();
        new Thread(() -> {
            String r = Elevation.startEngine(this);
            Live.engineLog = r;
            lastPing = 0;
            boolean ok = r.contains("✔");
            Live.engineErr = !ok;
            if (ok) Live.engineStatus = "● attivo";
            Live.engineStep = ok ? "Motore attivo ✔" : "Errore: " + lastLine(r);
            h.post(() -> { engLog.setText(r); unbusy(bAvviaEng); toast(ok ? "✔ Motore avviato" : "✘ Motore non avviato: " + lastLine(r)); updateEngineLed(); });
        }).start();
    }

    private void stopEngine() {
        shortToast("Arresto motore...");
        busy(bFermaEng, "FERMO...");
        Live.engineErr = false; Live.engineStep = "Arresto motore…";
        Live.engineBusy = true;
        updateEngineLed();
        if (Live.running && Live.sysRunning) stop();
        new Thread(() -> {
            EngineClient.quit(this);
            String still = null;
            try { Thread.sleep(600); still = EngineClient.ping(this); } catch (Exception ignored) {}
            final boolean ok = still == null;
            Live.engineBusy = false;
            Live.engineStatus = ok ? "spento" : "● attivo";
            Live.engineErr = !ok;
            Live.engineStep = ok ? "Motore fermato" : "Errore: il motore risponde ancora";
            lastPing = 0;
            h.post(() -> { engLog.setText(ok ? "Motore fermato." : "✘ Il motore risponde ancora."); unbusy(bFermaEng); toast(ok ? "✔ Motore fermato" : "✘ Arresto motore non riuscito"); updateEngineLed(); });
        }).start();
    }

    private static String firstLine(String s) { if (s == null) return ""; s = s.replace("✘ ", "").replace("✔ ", "").trim(); int i = s.indexOf('\n'); return i < 0 ? s : s.substring(0, i); }
    private static String lastLine(String s) { if (s == null) return ""; String[] a = s.trim().split("\n"); return a[a.length - 1].replace("✘ ", "").replace("✔ ", "").trim(); }

    /** 1.35: engine LED — amber busy, red error, green active, grey stopped. */
    private void updateEngineLed() {
        if (engLed == null) return;
        String st = Live.engineStatus == null ? "" : Live.engineStatus;
        boolean active = st.contains("attivo");
        int c;
        if (Live.engineBusy || Live.pairBusy) c = LED_A;
        else if (Live.engineErr && !active) c = LED_R;
        else if (active) c = LED_G;
        else c = LED_X;
        setLed(engLed, c);
        String line = Live.engineStep;
        if ((line == null || line.isEmpty()) && !Live.engineBusy) line = active ? "Motore attivo" : Elevation.isPaired(this) ? "Motore fermo — premi «Avvia motore»" : "Non associato — premi «Associa»";
        if (engLine != null) { engLine.setText(line); engLine.setTextColor(c == LED_R ? LED_R : c == LED_G ? LED_G : c == LED_A ? LED_A : MUTED); }
        if (!Live.pairBusy && bAssocia != null && bAssocia.getTag() != null && SystemClock.elapsedRealtime() - assocAt > 1500) unbusy(bAssocia);
    }

    private void pingEngineAsync() {
        long now = SystemClock.elapsedRealtime();
        if (pinging || now - lastPing < 2000) return;
        lastPing = now;
        pinging = true;
        new Thread(() -> {
            String p = EngineClient.ping(this);
            String ver = EngineClient.version(this);
            if (p != null) Live.engineStatus = p.contains(ver) ? "● attivo" : "● attivo (versione vecchia: premi «Avvia motore»)";
            else Live.engineStatus = Elevation.isPaired(this) ? "○ spento (associato)" : "○ non associato";
            pinging = false;
        }).start();
    }
}
