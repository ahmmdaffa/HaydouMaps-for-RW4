package com.haydou.maps;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Clean Indonesian control panel for HaydouMaps Bridge (Redmi Watch 4 SPP V1). */
public class MainActivity extends Activity implements NavState.UiObserver {
    private static final int REQ_PERMS = 101;

    private TextView statusPill;
    private TextView permSummary;
    private TextView navStatusView;
    private Spinner deviceSpinner;
    private EditText authInput;
    private EditText destInput;
    private Button btnConnect;
    private Button btnTheme;
    private TextView logView;

    private final List<String> pairedMacs = new ArrayList<>();
    private final List<String> pairedLabels = new ArrayList<>();
    private boolean authVisible = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        NavState.loadPrefs(this);
        buildUi();
        refreshPairedDevices();
        handleShareIntent(getIntent());
        NavState.setObserver(this);
        updateUiNow();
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
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B111B"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(22), pad, dp(28));
        scroll.addView(root);

        // Header Row
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("HaydouMaps Bridge");
        title.setTextSize(21);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(title);

        statusPill = new TextView(this);
        statusPill.setText("TERPUTUS");
        statusPill.setTextSize(12);
        statusPill.setTypeface(null, Typeface.BOLD);
        statusPill.setPadding(dp(12), dp(5), dp(12), dp(5));
        hdr.addView(statusPill);
        root.addView(hdr);

        TextView sub = new TextView(this);
        sub.setText("v1.0.2 · Peta Charcoal Kontras + Garis Biru + Sync Live Google Maps");
        sub.setTextSize(12);
        sub.setTextColor(Color.parseColor("#94A3B8"));
        sub.setPadding(0, dp(4), 0, dp(14));
        root.addView(sub);

        // Card 1: Watch Pairing & Auth Key
        LinearLayout card1 = makeCard();
        card1.addView(makeSectionTitle("1. Koneksi Redmi Watch 4"));

        card1.addView(makeLabel("Pilih Jam (Bluetooth Paired):"));
        deviceSpinner = new Spinner(this);
        deviceSpinner.setBackgroundColor(Color.parseColor("#1B2638"));
        deviceSpinner.setPadding(dp(8), dp(8), dp(8), dp(8));
        card1.addView(deviceSpinner, lpMatch(dp(44), 0, dp(4), 0, dp(10)));

        card1.addView(makeLabel("Auth Key Redmi Watch 4 (32 karakter hex):"));
        LinearLayout authRow = new LinearLayout(this);
        authRow.setOrientation(LinearLayout.HORIZONTAL);
        authInput = new EditText(this);
        authInput.setHint("0x2058d3f8...");
        authInput.setText(NavState.getSavedAuthKey(this));
        authInput.setTextColor(Color.WHITE);
        authInput.setHintTextColor(Color.parseColor("#64748B"));
        authInput.setSingleLine(true);
        authInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        authInput.setBackground(makeRoundedBg("#1B2638", 10));
        authInput.setPadding(dp(10), dp(10), dp(10), dp(10));
        authRow.addView(authInput, new LinearLayout.LayoutParams(0, dp(44), 1f));

        Button btnEye = makeButton("LIHAT", "#334155", Color.WHITE);
        btnEye.setOnClickListener(v -> {
            authVisible = !authVisible;
            authInput.setInputType(authVisible
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            btnEye.setText(authVisible ? "SEMBUNYI" : "LIHAT");
        });
        authRow.addView(btnEye, lpFixed(dp(86), dp(44), dp(8), 0, 0, 0));
        card1.addView(authRow, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(4), 0, dp(10)));

        LinearLayout btBtnRow = new LinearLayout(this);
        btBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnConnect = makeButton("SAMBUNGKAN JAM", "#0284C7", Color.WHITE);
        btnConnect.setOnClickListener(v -> onConnectClicked());
        btBtnRow.addView(btnConnect, new LinearLayout.LayoutParams(0, dp(46), 1f));

        Button btnDisconnect = makeButton("PUTUSKAN", "#7F1D1D", Color.parseColor("#FCA5A5"));
        btnDisconnect.setOnClickListener(v -> {
            Intent i = new Intent(this, WatchBridgeService.class);
            i.setAction(WatchBridgeService.ACTION_STOP);
            startService(i);
        });
        LinearLayout.LayoutParams lpDis = new LinearLayout.LayoutParams(dp(110), dp(46));
        lpDis.leftMargin = dp(8);
        btBtnRow.addView(btnDisconnect, lpDis);
        card1.addView(btBtnRow);
        root.addView(card1, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));

        // Card 2: Permissions
        LinearLayout card2 = makeCard();
        card2.addView(makeSectionTitle("2. Izin HP (Wajib Sekali di Awal)"));
        permSummary = new TextView(this);
        permSummary.setTextSize(12);
        permSummary.setTextColor(Color.parseColor("#CBD5E1"));
        card2.addView(permSummary, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(4), 0, dp(10)));

        LinearLayout pRow1 = new LinearLayout(this);
        pRow1.setOrientation(LinearLayout.HORIZONTAL);
        Button btnNotif = makeButton("IZIN NOTIF MAPS", "#1E3A5F", Color.parseColor("#7DD3FC"));
        btnNotif.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        pRow1.addView(btnNotif, new LinearLayout.LayoutParams(0, dp(42), 1f));

        Button btnPerms = makeButton("IZIN BT & GPS", "#1E3A5F", Color.parseColor("#7DD3FC"));
        btnPerms.setOnClickListener(v -> requestRuntimePermissions());
        LinearLayout.LayoutParams lpP2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lpP2.leftMargin = dp(8);
        pRow1.addView(btnPerms, lpP2);
        card2.addView(pRow1);

        Button btnBat = makeButton("ATUR BATERAI TIDAK DIBATASI", "#1E293B", Color.parseColor("#CBD5E1"));
        btnBat.setOnClickListener(v -> openBatterySettings());
        card2.addView(btnBat, lpMatch(dp(40), 0, dp(8), 0, 0));
        root.addView(card2, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));

        // Card 3: Navigation & Demo
        LinearLayout card3 = makeCard();
        card3.addView(makeSectionTitle("3. Navigasi Peta & Garis Biru"));

        navStatusView = new TextView(this);
        navStatusView.setTextSize(12);
        navStatusView.setTextColor(Color.parseColor("#93C5FD"));
        card3.addView(navStatusView, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(2), 0, dp(8)));

        card3.addView(makeLabel("Tujuan (WAJIB isi di sini / Share dari Google Maps agar garis biru tampil):"));

        destInput = new EditText(this);
        destInput.setHint("Contoh: Stasiun Tugu / Mall / Nama Jalan");
        destInput.setTextColor(Color.WHITE);
        destInput.setHintTextColor(Color.parseColor("#64748B"));
        destInput.setSingleLine(true);
        destInput.setBackground(makeRoundedBg("#1B2638", 10));
        destInput.setPadding(dp(10), dp(10), dp(10), dp(10));
        card3.addView(destInput, lpMatch(dp(44), 0, dp(4), 0, dp(10)));

        Button btnStartNav = makeButton("MULAI PETA + GOOGLE MAPS", "#059669", Color.WHITE);
        btnStartNav.setOnClickListener(v -> onStartRouteAndMaps());
        card3.addView(btnStartNav, lpMatch(dp(48), 0, 0, 0, dp(8)));

        LinearLayout navRow2 = new LinearLayout(this);
        navRow2.setOrientation(LinearLayout.HORIZONTAL);
        Button btnDemo = makeButton("TES DEMO KE JAM", "#0369A1", Color.WHITE);
        btnDemo.setOnClickListener(v -> onStartDemo());
        navRow2.addView(btnDemo, new LinearLayout.LayoutParams(0, dp(44), 1f));

        btnTheme = makeButton("TEMA: MALAM", "#1E293B", Color.parseColor("#38BDF8"));
        btnTheme.setOnClickListener(v -> {
            NavState.setDayTheme(this, !NavState.isDayTheme);
            sendBridgeAction(WatchBridgeService.ACTION_PUSH_THEME, null, false);
            updateUiNow();
        });
        LinearLayout.LayoutParams lpTh = new LinearLayout.LayoutParams(0, dp(44), 1f);
        lpTh.leftMargin = dp(8);
        navRow2.addView(btnTheme, lpTh);
        card3.addView(navRow2);
        root.addView(card3, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));

        // Card 4: Live Log
        LinearLayout card4 = makeCard();
        card4.addView(makeSectionTitle("Log Aktivitas Bluetooth & Navigasi"));
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(Color.parseColor("#94A3B8"));
        logView.setText("Menunggu aksi...");
        card4.addView(logView, lpMatch(ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(6), 0, 0));
        root.addView(card4);

        setContentView(scroll);
    }

    private void onConnectClicked() {
        if (!saveCurrentWatchConfig()) return;
        sendBridgeAction(WatchBridgeService.ACTION_START, null, false);
    }

    private void onStartDemo() {
        if (!saveCurrentWatchConfig()) return;
        sendBridgeAction(WatchBridgeService.ACTION_START_DEMO, null, false);
    }

    private void onStartRouteAndMaps() {
        String dest = destInput.getText().toString().trim();
        if (dest.isEmpty()) {
            Toast.makeText(this, "Ketik tujuan dulu atau Share dari Google Maps", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!saveCurrentWatchConfig()) return;
        // WatchBridgeService resolves exact lat,lon -> draws blue OSRM route -> launches Google Maps to the EXACT same pin!
        sendBridgeAction(WatchBridgeService.ACTION_START_ROUTE, dest, true);
        Toast.makeText(this, "Menghitung garis rute & membuka Google Maps...", Toast.LENGTH_SHORT).show();
    }

    private boolean saveCurrentWatchConfig() {
        int idx = deviceSpinner.getSelectedItemPosition();
        String mac = (idx >= 0 && idx < pairedMacs.size()) ? pairedMacs.get(idx) : NavState.getSavedMac(this);
        String key = authInput.getText().toString().trim();
        if (mac.isEmpty()) {
            Toast.makeText(this, "Pilih Redmi Watch 4 di daftar Bluetooth dulu (beri izin BT)", Toast.LENGTH_LONG).show();
            requestRuntimePermissions();
            return false;
        }
        String cleanKey = key.startsWith("0x") || key.startsWith("0X") ? key.substring(2) : key;
        if (cleanKey.length() != 32) {
            Toast.makeText(this, "Auth Key harus 32 karakter hex (contoh: 0x2058...)", Toast.LENGTH_LONG).show();
            return false;
        }
        NavState.saveWatchConfig(this, mac, key);
        return true;
    }

    private void sendBridgeAction(String action, String dest, boolean launchGmaps) {
        Intent i = new Intent(this, WatchBridgeService.class);
        i.setAction(action);
        if (dest != null) i.putExtra(WatchBridgeService.EXTRA_DEST, dest);
        i.putExtra(WatchBridgeService.EXTRA_LAUNCH_GMAPS, launchGmaps);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (shared != null && !shared.trim().isEmpty()) {
            destInput.setText(shared.trim());
            NavState.addLog("Menerima tujuan dari Google Maps Share");
            if (saveCurrentWatchConfig()) {
                sendBridgeAction(WatchBridgeService.ACTION_START_ROUTE, shared.trim(), false);
            }
        }
    }

    private void refreshPairedDevices() {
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
            pairedLabels.add("Ketuk 'IZIN BT & GPS' untuk memuat daftar jam");
        }

        if (pairedLabels.isEmpty()) {
            pairedLabels.add("Tidak ada perangkat Bluetooth paired");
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

    private void openBatterySettings() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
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
        boolean conn = NavState.watchConnected;
        statusPill.setText(conn ? "TERHUBUNG" : (NavState.serviceRunning ? "MENYAMBUNG" : "TERPUTUS"));
        statusPill.setBackground(makeRoundedBg(conn ? "#14532D" : (NavState.serviceRunning ? "#1E3A8A" : "#334155"), 20));
        statusPill.setTextColor(conn ? Color.parseColor("#86EFAC") : Color.WHITE);

        boolean hasNotif = isNotifListenerEnabled();
        boolean hasLoc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean hasBt = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        permSummary.setText(
                "Notif Maps: " + (hasNotif ? "OK" : "BELUM")
                + "  |  Bluetooth: " + (hasBt ? "OK" : "BELUM")
                + "  |  GPS: " + (hasLoc ? "OK" : "BELUM")
                + "\nStatus: " + NavState.connectionStatus);

        String gpsStr = NavState.hasGpsFix
                ? String.format(Locale.US, "GPS: %.4f, %.4f (%.0f\u00b0)", NavState.gpsLat, NavState.gpsLon, NavState.gpsBearing)
                : "GPS: Menunggu lokasi HP...";
        String routeStr = (NavState.routePoints != null && NavState.routePoints.size() >= 2)
                ? "Garis Biru: AKTIF (" + NavState.routePoints.size() + " titik)"
                : "Garis Biru: Belum ada (isi tujuan / Share dari Maps)";
        String arrowStr = NavState.arrowDebug.isEmpty() ? NavState.direction : NavState.arrowDebug;
        String rawStr = NavState.rawMapsNotif.isEmpty() ? "(belum ada notifikasi Google Maps masuk)" : NavState.rawMapsNotif;
        navStatusView.setText(gpsStr + "\n" + routeStr + "\nPanah: " + arrowStr + "\nMaps Notif: " + rawStr);

        btnTheme.setText(NavState.isDayTheme ? "TEMA: SIANG" : "TEMA: MALAM");
        String logs = NavState.getLogsText();
        logView.setText(logs.isEmpty() ? "Belum ada log. Tekan SAMBUNGKAN JAM atau TES DEMO KE JAM." : logs);
    }

    private LinearLayout makeCard() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(makeRoundedBg("#111A29", 14));
        int p = dp(14);
        l.setPadding(p, p, p, p);
        return l;
    }

    private TextView makeSectionTitle(String txt) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(15);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.parseColor("#38BDF8"));
        tv.setPadding(0, 0, 0, dp(6));
        return tv;
    }

    private TextView makeLabel(String txt) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(12);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        return tv;
    }

    private Button makeButton(String txt, String bgHex, int txtColor) {
        Button b = new Button(this);
        b.setText(txt);
        b.setTextSize(12);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextColor(txtColor);
        b.setAllCaps(false);
        b.setBackground(makeRoundedBg(bgHex, 10));
        return b;
    }

    private GradientDrawable makeRoundedBg(String hex, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(hex));
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private LinearLayout.LayoutParams lpMatch(int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    private LinearLayout.LayoutParams lpFixed(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
