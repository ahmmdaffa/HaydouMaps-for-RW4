package com.haydou.maps;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * HaydouMaps Bridge v1.1.0 — Warm cream + white card + golden-yellow hero + floating obsidian bottom bar.
 * No address search box: destination is chosen directly inside official Google Maps via "Buka Maps".
 */
public class MainActivity extends Activity implements NavState.UiObserver {
    private static final int REQ_PERMS = 101;
    private static final int REQ_MEDIA_PROJECTION = 202;

    // Palette matching user reference (warm cream, crisp white, obsidian black, golden yellow)
    private static final int COL_BG = Color.parseColor("#F4F3EE");
    private static final int COL_WHITE = Color.WHITE;
    private static final int COL_BORDER = Color.parseColor("#E8E6DE");
    private static final int COL_DARK = Color.parseColor("#141416");
    private static final int COL_GOLD = Color.parseColor("#F2D27C");
    private static final int COL_GOLD_SOFT = Color.parseColor("#FAF0CE");
    private static final int COL_TEXT_PRIMARY = Color.parseColor("#141416");
    private static final int COL_TEXT_MUTED = Color.parseColor("#6B7280");
    private static final int COL_GREEN = Color.parseColor("#16A34A");
    private static final int COL_GREEN_BG = Color.parseColor("#DCFCE7");
    private static final int COL_RED = Color.parseColor("#DC2626");
    private static final int COL_RED_BG = Color.parseColor("#FEE2E2");
    private static final int COL_AMBER = Color.parseColor("#D97706");

    private int activeTab = 0;
    private ScrollView tabHome;
    private ScrollView tabSettings;
    private ScrollView tabLogs;
    private TextView navBtnHome;
    private TextView navBtnSettings;
    private TextView navBtnLogs;

    // Header
    private View headerPermDot;

    // Home Tab widgets
    private TextView homeWatchStatus;
    private TextView homeWatchSub;
    private TextView homeModeTitle;
    private TextView homeModeSub;
    private TextView btnConnectLabel;
    private TextView chipMirror;
    private TextView chipGps;
    private TextView chipTheme;
    private TextView heroBadge;
    private TextView heroTitle;
    private TextView heroInstr;
    private TextView heroEta;
    private TextView metric1Label;
    private TextView metric1Val;
    private TextView metric2Val;
    private TextView metric3Val;
    private LinearLayout btnStopMirror;

    // Settings Tab widgets
    private Spinner deviceSpinner;
    private EditText authInput;
    private TextView pillNotifPerm;
    private TextView pillBtGpsPerm;
    private TextView pillBattPerm;
    private boolean authVisible = false;

    // Logs Tab widgets
    private TextView btnDemoLabel;
    private TextView rawNotifView;
    private TextView logView;

    private final List<String> pairedMacs = new ArrayList<>();
    private final List<String> pairedLabels = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureSystemBars();
        NavState.loadPrefs(this);
        buildUi();
        refreshPairedDevices();
        handleShareIntent(getIntent());
        NavState.setObserver(this);
        switchTab(0);
        updateUiNow();
    }

    private void configureSystemBars() {
        try {
            Window w = getWindow();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                w.setStatusBarColor(COL_BG);
                w.setNavigationBarColor(COL_BG);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                w.getDecorView().setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        NavState.setObserver(this);
        if (isNotifListenerEnabled() && !NavState.listenerConnected) {
            try {
                NotificationListenerService.requestRebind(new ComponentName(this, MapsNavListenerService.class));
            } catch (Throwable ignored) {}
        }
        refreshPairedDevices();
        updateUiNow();
    }

    @Override
    protected void onDestroy() {
        NavState.setObserver(null);
        super.onDestroy();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(COL_BG);

        tabHome = makeScrollTab(buildHomeContent());
        tabSettings = makeScrollTab(buildSettingsContent());
        tabLogs = makeScrollTab(buildLogsContent());

        root.addView(tabHome, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(tabSettings, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(tabLogs, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating Obsidian Bottom Navigation Bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setBackground(roundRect(COL_DARK, 31, 0, 0));
        bottomBar.setPadding(dp(8), dp(8), dp(8), dp(8));
        if (Build.VERSION.SDK_INT >= 21) bottomBar.setElevation(dp(8));

        navBtnHome = makeBottomTab("Beranda", () -> switchTab(0));
        navBtnSettings = makeBottomTab("Pengaturan", () -> switchTab(1));
        navBtnLogs = makeBottomTab("Log", () -> switchTab(2));
        bottomBar.addView(navBtnHome, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bottomBar.addView(navBtnSettings, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bottomBar.addView(navBtnLogs, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(62));
        blp.gravity = Gravity.BOTTOM;
        blp.setMargins(dp(20), 0, dp(20), dp(16));
        root.addView(bottomBar, blp);

        setContentView(root);
    }

    private ScrollView makeScrollTab(LinearLayout content) {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        sv.addView(content);
        return sv;
    }

    private LinearLayout buildHomeContent() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(18), dp(18), dp(104));

        // Top Minimalist Header
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(roundRect(COL_DARK, 21, 0, 0));
        badge.addView(new ChevronIconView(this, COL_GOLD), new FrameLayout.LayoutParams(
                dp(22), dp(22), Gravity.CENTER));
        hdr.addView(badge, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setPadding(dp(12), 0, 0, 0);
        TextView brand = new TextView(this);
        brand.setText("HaydouMaps");
        brand.setTextSize(19);
        brand.setTypeface(null, Typeface.BOLD);
        brand.setTextColor(COL_TEXT_PRIMARY);
        TextView brandSub = new TextView(this);
        brandSub.setText("Redmi Watch 4 \u00b7 v1.1.0");
        brandSub.setTextSize(12);
        brandSub.setTextColor(COL_TEXT_MUTED);
        titleCol.addView(brand);
        titleCol.addView(brandSub);
        hdr.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout permBtn = new FrameLayout(this);
        permBtn.setBackground(roundRect(COL_WHITE, 21, COL_BORDER, 1));
        permBtn.setOnClickListener(v -> switchTab(1));
        permBtn.addView(new GearDotIconView(this, COL_DARK), new FrameLayout.LayoutParams(
                dp(20), dp(20), Gravity.CENTER));
        headerPermDot = new View(this);
        headerPermDot.setBackground(roundRect(COL_AMBER, 5, COL_WHITE, 1));
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(10), dp(10));
        dotLp.gravity = Gravity.TOP | Gravity.END;
        dotLp.setMargins(0, dp(7), dp(7), 0);
        permBtn.addView(headerPermDot, dotLp);
        hdr.addView(permBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        col.addView(hdr, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(16)));

        // Main White Status & CTA Card
        LinearLayout mainCard = makeWhiteCard(26);
        LinearLayout statRow = new LinearLayout(this);
        statRow.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout leftStat = new LinearLayout(this);
        leftStat.setOrientation(LinearLayout.VERTICAL);
        TextView l1 = makeMutedLabel("Status Jam");
        homeWatchStatus = new TextView(this);
        homeWatchStatus.setText("Terputus");
        homeWatchStatus.setTextSize(22);
        homeWatchStatus.setTypeface(null, Typeface.BOLD);
        homeWatchStatus.setTextColor(COL_TEXT_PRIMARY);
        homeWatchSub = makeMutedLabel("Belum tersambung");
        leftStat.addView(l1);
        leftStat.addView(homeWatchStatus, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(2), 0, dp(2)));
        leftStat.addView(homeWatchSub);
        statRow.addView(leftStat, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View divider = new View(this);
        divider.setBackgroundColor(COL_BORDER);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(1), dp(54));
        dlp.setMargins(dp(12), dp(4), dp(12), 0);
        statRow.addView(divider, dlp);

        LinearLayout rightStat = new LinearLayout(this);
        rightStat.setOrientation(LinearLayout.VERTICAL);
        TextView l2 = makeMutedLabel("Mode Aktif");
        homeModeTitle = new TextView(this);
        homeModeTitle.setText("Mirror Maps");
        homeModeTitle.setTextSize(20);
        homeModeTitle.setTypeface(null, Typeface.BOLD);
        homeModeTitle.setTextColor(COL_TEXT_PRIMARY);
        homeModeSub = makeMutedLabel("Sync: Siap");
        rightStat.addView(l2);
        rightStat.addView(homeModeTitle, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(2), 0, dp(2)));
        rightStat.addView(homeModeSub);
        statRow.addView(rightStat, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mainCard.addView(statRow, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(16)));

        // Dual Primary Black Pill Buttons
        LinearLayout ctaRow = new LinearLayout(this);
        ctaRow.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout btnOpenMaps = makePillAction("Buka Maps", COL_GOLD, new ChevronIconView(this, COL_DARK), this::onOpenMapsClicked);
        btnOpenMaps.setLayoutParams(new LinearLayout.LayoutParams(0, dp(54), 1f));
        ctaRow.addView(btnOpenMaps);

        View spacer = new View(this);
        ctaRow.addView(spacer, new LinearLayout.LayoutParams(dp(10), dp(1)));

        TextView[] connOut = new TextView[1];
        LinearLayout btnConnect = makePillActionWithRef("Sambungkan", COL_WHITE, new WatchIconView(this, COL_DARK), this::onToggleConnectClicked, connOut);
        btnConnectLabel = connOut[0];
        btnConnect.setLayoutParams(new LinearLayout.LayoutParams(0, dp(54), 1f));
        ctaRow.addView(btnConnect);

        mainCard.addView(ctaRow);
        col.addView(mainCard, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(18)));

        // Section Label + Mode Chips
        TextView secMode = new TextView(this);
        secMode.setText("Pilih Mode");
        secMode.setTextSize(15);
        secMode.setTypeface(null, Typeface.BOLD);
        secMode.setTextColor(COL_TEXT_PRIMARY);
        col.addView(secMode, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, dp(4), 0, 0, dp(10)));

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipMirror = makeChip("Mirror Maps", () -> onSelectMode(NavState.MODE_MIRROR));
        chipGps = makeChip("GPS Hemat", () -> onSelectMode(NavState.MODE_GPS));
        chipTheme = makeChip("Malam", this::onToggleTheme);

        LinearLayout.LayoutParams cLp1 = new LinearLayout.LayoutParams(0, dp(40), 1.15f);
        cLp1.rightMargin = dp(8);
        LinearLayout.LayoutParams cLp2 = new LinearLayout.LayoutParams(0, dp(40), 1.05f);
        cLp2.rightMargin = dp(8);
        LinearLayout.LayoutParams cLp3 = new LinearLayout.LayoutParams(0, dp(40), 0.85f);
        chipRow.addView(chipMirror, cLp1);
        chipRow.addView(chipGps, cLp2);
        chipRow.addView(chipTheme, cLp3);
        col.addView(chipRow, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(18)));

        // Hero Golden-Yellow Card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(roundRect(COL_GOLD, 26, 0, 0));
        hero.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout heroHdr = new LinearLayout(this);
        heroHdr.setOrientation(LinearLayout.HORIZONTAL);
        heroHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView heroHdrTxt = new TextView(this);
        heroHdrTxt.setText("Navigasi Live");
        heroHdrTxt.setTextSize(15);
        heroHdrTxt.setTypeface(null, Typeface.BOLD);
        heroHdrTxt.setTextColor(COL_TEXT_PRIMARY);
        heroHdrTxt.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        heroHdr.addView(heroHdrTxt);

        heroBadge = new TextView(this);
        heroBadge.setText("SIAP");
        heroBadge.setTextSize(11);
        heroBadge.setTypeface(null, Typeface.BOLD);
        heroBadge.setPadding(dp(12), dp(4), dp(12), dp(4));
        heroHdr.addView(heroBadge);
        hero.addView(heroHdr, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));

        heroTitle = new TextView(this);
        heroTitle.setText("Pilih tujuan di Google Maps");
        heroTitle.setTextSize(23);
        heroTitle.setTypeface(null, Typeface.BOLD);
        heroTitle.setTextColor(COL_TEXT_PRIMARY);
        heroTitle.setMaxLines(2);
        heroTitle.setEllipsize(TextUtils.TruncateAt.END);
        hero.addView(heroTitle, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(4)));

        heroInstr = new TextView(this);
        heroInstr.setText("Ketuk Buka Maps di atas untuk mulai navigasi.");
        heroInstr.setTextSize(14);
        heroInstr.setTextColor(Color.parseColor("#3F3A26"));
        heroInstr.setMaxLines(2);
        heroInstr.setEllipsize(TextUtils.TruncateAt.END);
        hero.addView(heroInstr, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(2)));

        heroEta = new TextView(this);
        heroEta.setText("Mode senyap (tanpa getar & suara)");
        heroEta.setTextSize(13);
        heroEta.setTypeface(null, Typeface.BOLD);
        heroEta.setTextColor(Color.parseColor("#2B2719"));
        hero.addView(heroEta, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(14)));

        // 3 Cream-Gold Metric Chips
        LinearLayout metrics = new LinearLayout(this);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] m1 = makeMetricChip("Mirror", "OFF");
        metric1Label = m1[0];
        metric1Val = m1[1];
        TextView[] m2 = makeMetricChip("Notif", "BELUM");
        metric2Val = m2[1];
        TextView[] m3 = makeMetricChip("Sync", "Siap");
        metric3Val = m3[1];

        LinearLayout.LayoutParams ml1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ml1.rightMargin = dp(8);
        LinearLayout.LayoutParams ml2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ml2.rightMargin = dp(8);
        LinearLayout.LayoutParams ml3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f);
        metrics.addView((View) m1[0].getParent(), ml1);
        metrics.addView((View) m2[0].getParent(), ml2);
        metrics.addView((View) m3[0].getParent(), ml3);
        hero.addView(metrics);

        // Stop Mirror button (shown only while Mirror active)
        btnStopMirror = new LinearLayout(this);
        btnStopMirror.setGravity(Gravity.CENTER);
        btnStopMirror.setBackground(roundRect(COL_DARK, 22, 0, 0));
        btnStopMirror.setVisibility(View.GONE);
        btnStopMirror.setOnClickListener(v -> sendBridgeAction(WatchBridgeService.ACTION_STOP_MIRROR));
        TextView stopTxt = new TextView(this);
        stopTxt.setText("Hentikan Mirror");
        stopTxt.setTextSize(13);
        stopTxt.setTypeface(null, Typeface.BOLD);
        stopTxt.setTextColor(COL_WHITE);
        btnStopMirror.addView(stopTxt);
        hero.addView(btnStopMirror, lpMatch(dp(44), 0, dp(12), 0, 0));

        col.addView(hero);
        return col;
    }

    private LinearLayout buildSettingsContent() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(22), dp(18), dp(104));

        TextView hdr = new TextView(this);
        hdr.setText("Pengaturan");
        hdr.setTextSize(24);
        hdr.setTypeface(null, Typeface.BOLD);
        hdr.setTextColor(COL_TEXT_PRIMARY);
        col.addView(hdr, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(4)));

        TextView sub = makeMutedLabel("Koneksi Bluetooth SPP V1 Redmi Watch 4 & izin sistem");
        col.addView(sub, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(16)));

        // Watch & Auth Key Card
        LinearLayout watchCard = makeWhiteCard(22);
        watchCard.addView(makeCardTitle("Perangkat Jam & Auth Key"));

        watchCard.addView(makeMutedLabel("Pilih Redmi Watch 4 (Bluetooth Paired):"),
                lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(10), 0, dp(4)));
        deviceSpinner = new Spinner(this);
        deviceSpinner.setBackground(roundRect(COL_BG, 14, COL_BORDER, 1));
        deviceSpinner.setPadding(dp(8), dp(6), dp(8), dp(6));
        watchCard.addView(deviceSpinner, lpMatch(dp(46), 0, 0, 0, dp(12)));

        watchCard.addView(makeMutedLabel("Auth Key (32 karakter hex):"),
                lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(4)));
        LinearLayout authRow = new LinearLayout(this);
        authRow.setOrientation(LinearLayout.HORIZONTAL);
        authInput = new EditText(this);
        authInput.setHint("0x2058d3f8...");
        authInput.setText(NavState.getSavedAuthKey(this));
        authInput.setTextColor(COL_TEXT_PRIMARY);
        authInput.setHintTextColor(Color.parseColor("#9CA3AF"));
        authInput.setSingleLine(true);
        authInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        authInput.setBackground(roundRect(COL_BG, 14, COL_BORDER, 1));
        authInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        authRow.addView(authInput, new LinearLayout.LayoutParams(0, dp(46), 1f));

        Button btnEye = makeFlatBtn("Lihat", COL_GOLD_SOFT, COL_TEXT_PRIMARY);
        btnEye.setOnClickListener(v -> {
            authVisible = !authVisible;
            authInput.setInputType(authVisible
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            btnEye.setText(authVisible ? "Sembunyi" : "Lihat");
        });
        LinearLayout.LayoutParams eyeLp = new LinearLayout.LayoutParams(dp(90), dp(46));
        eyeLp.leftMargin = dp(8);
        authRow.addView(btnEye, eyeLp);
        watchCard.addView(authRow, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(14)));

        Button btnSave = makeFlatBtn("Simpan Pengaturan", COL_DARK, COL_WHITE);
        btnSave.setOnClickListener(v -> {
            if (saveCurrentWatchConfig()) {
                Toast.makeText(this, "Pengaturan jam tersimpan", Toast.LENGTH_SHORT).show();
                updateUiNow();
            }
        });
        watchCard.addView(btnSave, lpMatch(dp(48), 0, 0, 0, 0));
        col.addView(watchCard, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(14)));

        // Permissions Card
        LinearLayout permCard = makeWhiteCard(22);
        permCard.addView(makeCardTitle("3 Izin Penting Android / MIUI"));

        TextView[] p1 = new TextView[1];
        permCard.addView(makePermRow("Notif Google Maps", "Baca belokan, jarak & ETA asli", "Atur", p1,
                () -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))),
                lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(12), 0, dp(10)));
        pillNotifPerm = p1[0];

        TextView[] p2 = new TextView[1];
        permCard.addView(makePermRow("Bluetooth & GPS", "Koneksi jam + lokasi akurat", "Izinkan", p2,
                this::requestRuntimePermissions),
                lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));
        pillBtGpsPerm = p2[0];

        TextView[] p3 = new TextView[1];
        permCard.addView(makePermRow("Baterai MIUI", "Pilih 'Tidak dibatasi' agar stabil", "Buka", p3,
                this::openBatterySettings));
        pillBattPerm = p3[0];
        col.addView(permCard, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(14)));

        // Compact Tip Card
        LinearLayout tipCard = makeWhiteCard(22);
        tipCard.addView(makeCardTitle("Tips Pakai Cepat"));
        TextView tips = new TextView(this);
        tips.setText("1. Tutup Mi Fitness sementara saat navigasi agar Bluetooth tidak rebutan.\n"
                + "2. Mode Mirror: ketuk Buka Maps, izinkan tangkap layar, lalu pakai Google Maps seperti biasa.\n"
                + "3. Mode GPS Hemat: layar HP boleh mati — cukup Bagikan lokasi dari Google Maps ke HaydouMaps.");
        tips.setTextSize(13);
        tips.setLineSpacing(dp(3), 1f);
        tips.setTextColor(COL_TEXT_MUTED);
        tipCard.addView(tips, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(8), 0, 0));
        col.addView(tipCard);

        return col;
    }

    private LinearLayout buildLogsContent() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(22), dp(18), dp(104));

        TextView hdr = new TextView(this);
        hdr.setText("Log & Demo");
        hdr.setTextSize(24);
        hdr.setTypeface(null, Typeface.BOLD);
        hdr.setTextColor(COL_TEXT_PRIMARY);
        col.addView(hdr, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(4)));

        TextView sub = makeMutedLabel("Tes tampilan jam & pantau aktivitas Bluetooth / Maps");
        col.addView(sub, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(16)));

        LinearLayout demoCard = makeWhiteCard(22);
        demoCard.addView(makeCardTitle("Simulasi Tampilan Jam"));
        TextView dSub = makeMutedLabel("Kirim simulasi rute kiri/kanan/bundaran ke Redmi Watch 4.");
        demoCard.addView(dSub, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(4), 0, dp(12)));
        LinearLayout btnDemo = new LinearLayout(this);
        btnDemo.setGravity(Gravity.CENTER);
        btnDemo.setBackground(roundRect(COL_DARK, 24, 0, 0));
        btnDemo.setOnClickListener(v -> onToggleDemoClicked());
        btnDemoLabel = new TextView(this);
        btnDemoLabel.setText("Tes Demo ke Jam");
        btnDemoLabel.setTextSize(14);
        btnDemoLabel.setTypeface(null, Typeface.BOLD);
        btnDemoLabel.setTextColor(COL_WHITE);
        btnDemo.addView(btnDemoLabel);
        demoCard.addView(btnDemo, lpMatch(dp(48), 0, 0, 0, 0));
        col.addView(demoCard, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(14)));

        LinearLayout rawCard = makeWhiteCard(22);
        rawCard.addView(makeCardTitle("Maps Notif (Debug)"));
        rawNotifView = new TextView(this);
        rawNotifView.setTextSize(12);
        rawNotifView.setTypeface(Typeface.MONOSPACE);
        rawNotifView.setTextColor(COL_TEXT_PRIMARY);
        rawNotifView.setText("(belum ada notifikasi Google Maps masuk)");
        rawCard.addView(rawNotifView, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(6), 0, 0));
        col.addView(rawCard, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(14)));

        LinearLayout logCard = makeWhiteCard(22);
        logCard.addView(makeCardTitle("Log Aktivitas"));
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(Color.parseColor("#374151"));
        logView.setText("Menunggu aksi...");
        logCard.addView(logView, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(8), 0, 0));
        col.addView(logCard);

        return col;
    }

    private void switchTab(int idx) {
        activeTab = idx;
        tabHome.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        tabSettings.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        tabLogs.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);

        styleBottomTab(navBtnHome, idx == 0);
        styleBottomTab(navBtnSettings, idx == 1);
        styleBottomTab(navBtnLogs, idx == 2);
    }

    private void styleBottomTab(TextView tv, boolean active) {
        if (active) {
            tv.setBackground(roundRect(COL_GOLD, 23, 0, 0));
            tv.setTextColor(COL_DARK);
            tv.setTypeface(null, Typeface.BOLD);
        } else {
            tv.setBackgroundColor(Color.TRANSPARENT);
            tv.setTextColor(Color.parseColor("#A1A1AA"));
            tv.setTypeface(null, Typeface.NORMAL);
        }
    }

    private void onOpenMapsClicked() {
        if (NavState.navMode == NavState.MODE_MIRROR && !NavState.mirrorActive) {
            if (!saveCurrentWatchConfig()) {
                switchTab(1);
                return;
            }
            sendBridgeAction(WatchBridgeService.ACTION_START);
            requestMediaProjectionForMaps();
            return;
        }
        launchGoogleMaps();
    }

    private void requestMediaProjectionForMaps() {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                Toast.makeText(this, "Perangkat tidak mendukung Mirror layar", Toast.LENGTH_SHORT).show();
                launchGoogleMaps();
                return;
            }
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
        } catch (Throwable t) {
            Toast.makeText(this, "Gagal meminta izin Mirror: " + t.getMessage(), Toast.LENGTH_SHORT).show();
            launchGoogleMaps();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent i = new Intent(this, WatchBridgeService.class);
                i.setAction(WatchBridgeService.ACTION_START_MIRROR);
                i.putExtra(WatchBridgeService.EXTRA_RESULT_CODE, resultCode);
                i.putExtra(WatchBridgeService.EXTRA_RESULT_DATA, data);
                i.putExtra(WatchBridgeService.EXTRA_LAUNCH_GMAPS, true);
                startSvc(i);
                Toast.makeText(this, "Mirror aktif! Membuka Google Maps...", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Izin Mirror dibatalkan", Toast.LENGTH_SHORT).show();
            }
            updateUiNow();
        }
    }

    private void launchGoogleMaps() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.maps");
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            } else {
                Toast.makeText(this, "Google Maps tidak ditemukan di HP", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Gagal membuka Google Maps", Toast.LENGTH_SHORT).show();
        }
    }

    private void onToggleConnectClicked() {
        if (NavState.serviceRunning) {
            sendBridgeAction(WatchBridgeService.ACTION_STOP);
        } else {
            if (!saveCurrentWatchConfig()) {
                switchTab(1);
                return;
            }
            sendBridgeAction(WatchBridgeService.ACTION_START);
        }
    }

    private void onSelectMode(int mode) {
        NavState.setNavMode(this, mode);
        if (NavState.serviceRunning) {
            Intent i = new Intent(this, WatchBridgeService.class);
            i.setAction(WatchBridgeService.ACTION_SET_MODE);
            i.putExtra(WatchBridgeService.EXTRA_MODE, mode);
            startSvc(i);
        }
        updateUiNow();
    }

    private void onToggleTheme() {
        boolean next = !NavState.isDayTheme;
        NavState.setDayTheme(this, next);
        if (NavState.serviceRunning) {
            sendBridgeAction(WatchBridgeService.ACTION_PUSH_THEME);
        }
        updateUiNow();
    }

    private void onToggleDemoClicked() {
        if (NavState.isDemo) {
            sendBridgeAction(WatchBridgeService.ACTION_STOP_DEMO);
        } else {
            if (!saveCurrentWatchConfig()) {
                switchTab(1);
                return;
            }
            sendBridgeAction(WatchBridgeService.ACTION_START_DEMO);
            Toast.makeText(this, "Demo dikirim ke Redmi Watch 4", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean saveCurrentWatchConfig() {
        int idx = deviceSpinner != null ? deviceSpinner.getSelectedItemPosition() : -1;
        String mac = (idx >= 0 && idx < pairedMacs.size()) ? pairedMacs.get(idx) : NavState.getSavedMac(this);
        String key = authInput != null ? authInput.getText().toString().trim() : NavState.getSavedAuthKey(this);
        if (mac.isEmpty()) {
            Toast.makeText(this, "Pilih Redmi Watch 4 di Pengaturan dulu (beri izin BT)", Toast.LENGTH_LONG).show();
            return false;
        }
        String cleanKey = (key.startsWith("0x") || key.startsWith("0X")) ? key.substring(2) : key;
        if (cleanKey.length() != 32) {
            Toast.makeText(this, "Auth Key harus 32 karakter hex (Pengaturan)", Toast.LENGTH_LONG).show();
            return false;
        }
        NavState.saveWatchConfig(this, mac, key);
        return true;
    }

    private void sendBridgeAction(String action) {
        Intent i = new Intent(this, WatchBridgeService.class);
        i.setAction(action);
        startSvc(i);
    }

    private void startSvc(Intent i) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (shared != null && !shared.trim().isEmpty()) {
            NavState.addLog("Menerima tujuan dari Share Google Maps");
            NavState.setNavMode(this, NavState.MODE_GPS);
            if (saveCurrentWatchConfig()) {
                Intent i = new Intent(this, WatchBridgeService.class);
                i.setAction(WatchBridgeService.ACTION_START_ROUTE);
                i.putExtra(WatchBridgeService.EXTRA_DEST, shared.trim());
                i.putExtra(WatchBridgeService.EXTRA_LAUNCH_GMAPS, false);
                startSvc(i);
                Toast.makeText(this, "Rute GPS Hemat disiapkan dari Share Maps", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void refreshPairedDevices() {
        if (deviceSpinner == null) return;
        pairedMacs.clear();
        pairedLabels.clear();
        String savedMac = NavState.getSavedMac(this);
        int selectedIdx = 0;

        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && adapter.isEnabled()) {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    int idx = 0;
                    for (BluetoothDevice d : bonded) {
                        String name = d.getName() != null ? d.getName() : "Perangkat Bluetooth";
                        String mac = d.getAddress();
                        pairedMacs.add(mac);
                        pairedLabels.add(name + " (" + mac + ")");
                        if (mac.equalsIgnoreCase(savedMac)) {
                            selectedIdx = idx;
                        } else if (savedMac.isEmpty() && name.toLowerCase().contains("redmi watch 4")) {
                            selectedIdx = idx;
                        }
                        idx++;
                    }
                }
            }
        } catch (SecurityException ignored) {
            pairedLabels.add("Ketuk 'Izinkan' di bawah untuk memuat jam");
        }

        if (pairedLabels.isEmpty()) {
            pairedLabels.add("Belum ada perangkat Bluetooth paired");
        }

        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, pairedLabels);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        deviceSpinner.setAdapter(ad);
        if (selectedIdx < pairedLabels.size()) {
            deviceSpinner.setSelection(selectedIdx);
        }
    }

    private void requestRuntimePermissions() {
        List<String> req = new ArrayList<>();
        req.add(Manifest.permission.ACCESS_FINE_LOCATION);
        req.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 31) {
            req.add(Manifest.permission.BLUETOOTH_CONNECT);
            req.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        requestPermissions(req.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        refreshPairedDevices();
        updateUiNow();
    }

    private boolean isNotifListenerEnabled() {
        String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        if (flat == null) return false;
        ComponentName cn = new ComponentName(this, MapsNavListenerService.class);
        return flat.contains(cn.flattenToString());
    }

    private boolean isIgnoringBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                    || (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void openBatterySettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isIgnoringBattery()) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return;
            }
        } catch (Throwable ignored) {}
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    @Override
    public void onStateChanged() {
        runOnUiThread(this::updateUiNow);
    }

    private void updateUiNow() {
        boolean hasNotif = isNotifListenerEnabled();
        boolean hasLoc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean hasBt = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        boolean hasBatt = isIgnoringBattery();
        boolean allPerm = hasNotif && hasLoc && hasBt;

        // Header perm indicator
        headerPermDot.setBackground(roundRect(allPerm ? COL_GREEN : COL_AMBER, 5, COL_WHITE, 1));

        // Status Card
        boolean conn = NavState.watchConnected;
        homeWatchStatus.setText(conn ? "Terhubung" : (NavState.serviceRunning ? "Menyambung" : "Terputus"));
        homeWatchStatus.setTextColor(conn ? COL_GREEN : COL_TEXT_PRIMARY);
        homeWatchSub.setText(NavState.connectionStatus);

        boolean isMirrorMode = (NavState.navMode == NavState.MODE_MIRROR);
        homeModeTitle.setText(isMirrorMode ? "Mirror Maps" : "GPS Hemat");
        homeModeSub.setText("Sync: " + NavState.syncStat);

        btnConnectLabel.setText(NavState.serviceRunning ? "Putuskan" : "Sambungkan");

        // Mode & theme chips
        styleChip(chipMirror, isMirrorMode);
        styleChip(chipGps, !isMirrorMode);
        chipTheme.setText(NavState.isDayTheme ? "Siang" : "Malam");
        styleChip(chipTheme, false);

        // Hero Card
        boolean activeBadge = NavState.mirrorActive || NavState.isLive || NavState.isDemo;
        if (NavState.mirrorActive) {
            heroBadge.setText("MIRROR");
            heroBadge.setBackground(roundRect(COL_GREEN, 12, 0, 0));
            heroBadge.setTextColor(COL_WHITE);
        } else if (NavState.isLive) {
            heroBadge.setText("LIVE");
            heroBadge.setBackground(roundRect(COL_GREEN, 12, 0, 0));
            heroBadge.setTextColor(COL_WHITE);
        } else if (NavState.isDemo) {
            heroBadge.setText("DEMO");
            heroBadge.setBackground(roundRect(COL_DARK, 12, 0, 0));
            heroBadge.setTextColor(COL_GOLD);
        } else {
            heroBadge.setText("SIAP");
            heroBadge.setBackground(roundRect(COL_DARK, 12, 0, 0));
            heroBadge.setTextColor(COL_WHITE);
        }

        if (activeBadge) {
            heroTitle.setText(NavState.distance + " \u00b7 " + prettyDir(NavState.direction));
            heroInstr.setText(NavState.instruction);
            heroEta.setText(NavState.eta.isEmpty() ? "Mengikuti Google Maps" : NavState.eta);
        } else {
            heroTitle.setText("Pilih tujuan di Google Maps");
            heroInstr.setText(isMirrorMode
                    ? "Ketuk Buka Maps untuk mulai Mirror sama persis ke jam."
                    : "Buka Google Maps lalu Bagikan/Share tujuan ke HaydouMaps.");
            heroEta.setText("Mode senyap (tanpa getar & suara)");
        }

        if (isMirrorMode) {
            metric1Label.setText("Mirror");
            metric1Val.setText(NavState.mirrorActive ? "AKTIF" : "SIAP");
        } else {
            metric1Label.setText("GPS");
            metric1Val.setText(NavState.hasGpsFix ? "OK" : "CARI");
        }
        metric2Val.setText(hasNotif ? (NavState.listenerConnected ? "AKTIF" : "ON") : "OFF");
        metric3Val.setText(NavState.lastAckMs > 0 ? (NavState.lastAckMs + " ms") : NavState.syncStat);

        btnStopMirror.setVisibility(NavState.mirrorActive ? View.VISIBLE : View.GONE);

        // Settings pills
        stylePermPill(pillNotifPerm, hasNotif);
        stylePermPill(pillBtGpsPerm, hasBt && hasLoc);
        stylePermPill(pillBattPerm, hasBatt);

        // Logs tab
        btnDemoLabel.setText(NavState.isDemo ? "Hentikan Demo" : "Tes Demo ke Jam");
        String rawStr = NavState.rawMapsNotif.isEmpty() ? "(belum ada notifikasi Google Maps masuk)" : NavState.rawMapsNotif;
        rawNotifView.setText("Panah: " + (NavState.arrowDebug.isEmpty() ? NavState.direction : NavState.arrowDebug)
                + "\n" + rawStr);
        String logs = NavState.getLogsText();
        logView.setText(logs.isEmpty() ? "Belum ada log. Tekan Sambungkan atau Buka Maps." : logs);
    }

    private void styleChip(TextView tv, boolean active) {
        if (active) {
            tv.setBackground(roundRect(COL_DARK, 20, 0, 0));
            tv.setTextColor(COL_GOLD);
            tv.setTypeface(null, Typeface.BOLD);
        } else {
            tv.setBackground(roundRect(COL_WHITE, 20, COL_BORDER, 1));
            tv.setTextColor(COL_TEXT_PRIMARY);
            tv.setTypeface(null, Typeface.BOLD);
        }
    }

    private void stylePermPill(TextView pill, boolean ok) {
        pill.setText(ok ? "OK" : "BELUM");
        pill.setBackground(roundRect(ok ? COL_GREEN_BG : COL_RED_BG, 10, 0, 0));
        pill.setTextColor(ok ? COL_GREEN : COL_RED);
    }

    private static String prettyDir(String dir) {
        if (dir == null) return "Lurus";
        switch (dir) {
            case "LEFT": return "Belok Kiri";
            case "RIGHT": return "Belok Kanan";
            case "SLIGHT_LEFT": return "Serong Kiri";
            case "SLIGHT_RIGHT": return "Serong Kanan";
            case "SHARP_LEFT": return "Tajam Kiri";
            case "SHARP_RIGHT": return "Tajam Kanan";
            case "UTURN": return "Putar Balik";
            case "ROUNDABOUT": return "Bundaran";
            case "ARRIVE": return "Tiba";
            case "IDLE": return "Siap";
            default: return "Lurus";
        }
    }

    // ---------- UI Builder Helpers ----------

    private LinearLayout makeWhiteCard(int radiusDp) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(roundRect(COL_WHITE, radiusDp, COL_BORDER, 1));
        l.setPadding(dp(18), dp(18), dp(18), dp(18));
        return l;
    }

    private TextView makeCardTitle(String txt) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(15);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(COL_TEXT_PRIMARY);
        return tv;
    }

    private TextView makeMutedLabel(String txt) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(12);
        tv.setTextColor(COL_TEXT_MUTED);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    private TextView makeChip(String txt, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(13);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(8), 0, dp(8), 0);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private TextView makeBottomTab(String label, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(13);
        tv.setGravity(Gravity.CENTER);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private LinearLayout makePillAction(String label, int iconBg, View iconView, Runnable onClick) {
        return makePillActionWithRef(label, iconBg, iconView, onClick, null);
    }

    private LinearLayout makePillActionWithRef(String label, int iconBg, View iconView, Runnable onClick, TextView[] refOut) {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(roundRect(COL_DARK, 27, 0, 0));
        pill.setPadding(dp(7), dp(7), dp(12), dp(7));
        pill.setOnClickListener(v -> onClick.run());

        FrameLayout icBox = new FrameLayout(this);
        icBox.setBackground(roundRect(iconBg, 14, 0, 0));
        icBox.addView(iconView, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        pill.addView(icBox, new LinearLayout.LayoutParams(dp(40), dp(40)));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(14);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(COL_WHITE);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(6);
        pill.addView(tv, tlp);
        if (refOut != null) refOut[0] = tv;
        return pill;
    }

    private TextView[] makeMetricChip(String label, String val) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundRect(COL_GOLD_SOFT, 14, 0, 0));
        box.setPadding(dp(10), dp(8), dp(10), dp(8));

        TextView lTv = new TextView(this);
        lTv.setText(label);
        lTv.setTextSize(11);
        lTv.setTextColor(Color.parseColor("#6B5E38"));
        TextView vTv = new TextView(this);
        vTv.setText(val);
        vTv.setTextSize(13);
        vTv.setTypeface(null, Typeface.BOLD);
        vTv.setTextColor(COL_TEXT_PRIMARY);
        vTv.setMaxLines(1);
        vTv.setEllipsize(TextUtils.TruncateAt.END);

        box.addView(lTv);
        box.addView(vTv);
        return new TextView[]{lTv, vTv};
    }

    private LinearLayout makePermRow(String title, String desc, String btnText, TextView[] pillOut, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundRect(COL_BG, 16, 0, 0));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(COL_TEXT_PRIMARY);
        TextView d = makeMutedLabel(desc);
        info.addView(t);
        info.addView(d);
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView pill = new TextView(this);
        pill.setTextSize(11);
        pill.setTypeface(null, Typeface.BOLD);
        pill.setPadding(dp(8), dp(3), dp(8), dp(3));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.rightMargin = dp(8);
        row.addView(pill, plp);
        pillOut[0] = pill;

        Button btn = makeFlatBtn(btnText, COL_DARK, COL_WHITE);
        btn.setTextSize(12);
        btn.setPadding(dp(10), 0, dp(10), 0);
        btn.setOnClickListener(v -> onClick.run());
        row.addView(btn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        return row;
    }

    private Button makeFlatBtn(String txt, int bg, int fg) {
        Button b = new Button(this);
        b.setText(txt);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextSize(13);
        b.setBackground(roundRect(bg, 16, 0, 0));
        if (Build.VERSION.SDK_INT >= 21) b.setStateListAnimator(null);
        return b;
    }

    private GradientDrawable roundRect(int fill, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor);
        return d;
    }

    private LinearLayout.LayoutParams lpMatch(int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------- Crisp Vector Canvas Icons (zero bitmap bloat) ----------

    private static final class ChevronIconView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        ChevronIconView(Context ctx, int color) {
            super(ctx);
            paint.setColor(color);
            paint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            path.reset();
            path.moveTo(w * 0.50f, h * 0.12f);
            path.lineTo(w * 0.86f, h * 0.86f);
            path.lineTo(w * 0.50f, h * 0.68f);
            path.lineTo(w * 0.14f, h * 0.86f);
            path.close();
            canvas.drawPath(path, paint);
        }
    }

    private static final class WatchIconView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        WatchIconView(Context ctx, int color) {
            super(ctx);
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            p.setStrokeWidth(Math.max(2f, w * 0.11f));
            canvas.drawRoundRect(w * 0.22f, h * 0.22f, w * 0.78f, h * 0.78f, w * 0.16f, w * 0.16f, p);
            canvas.drawLine(w * 0.34f, h * 0.08f, w * 0.66f, h * 0.08f, p);
            canvas.drawLine(w * 0.34f, h * 0.92f, w * 0.66f, h * 0.92f, p);
        }
    }

    private static final class GearDotIconView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        GearDotIconView(Context ctx, int color) {
            super(ctx);
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float sw = Math.max(2f, w * 0.11f);
            p.setStrokeWidth(sw);
            canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.24f, p);
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4.0;
                float x1 = (float) (w * 0.5 + Math.cos(a) * w * 0.31);
                float y1 = (float) (h * 0.5 + Math.sin(a) * h * 0.31);
                float x2 = (float) (w * 0.5 + Math.cos(a) * w * 0.44);
                float y2 = (float) (h * 0.5 + Math.sin(a) * h * 0.44);
                canvas.drawLine(x1, y1, x2, y2, p);
            }
        }
    }
}
