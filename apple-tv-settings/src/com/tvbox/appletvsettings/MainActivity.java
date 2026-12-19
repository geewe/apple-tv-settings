package com.tvbox.appletvsettings;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.os.PowerManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.Uri;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.RouteInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONObject;

public class MainActivity extends Activity {

    static final int AREA_SIDEBAR = 0, AREA_CONTENT = 1;
    static final int OV_NONE = 0, OV_CONFIRM = 1, OV_OPTIONS = 2, OV_KEYBOARD = 3, OV_MESSAGE = 4;

    SettingsView view;
    final ArrayList<Models.Category> cats = new ArrayList<>();
    ArrayList<Models.Group> groups = new ArrayList<>();
    final ArrayList<Models.Row> flatRows = new ArrayList<>();

    int catIdx = 0, focusArea = AREA_SIDEBAR, sidebarFocus = 0, contentFocus = 0;
    float sidebarPos = 0f, contentPos = 0f, scrollCur = 0f, scrollTarget = 0f;

    // overlay
    int overlay = OV_NONE;
    String ovTitle = "", ovMessage = "";
    String[] ovOptions;
    Runnable[] ovActions;
    int ovFocus = 0;
    Runnable ovOnConfirm;

    // keyboard
    String kbSsid = "";
    boolean kbSecure = true;
    final StringBuilder kbText = new StringBuilder();
    boolean kbShift = false, kbSymbols = false;

    // data
    final ArrayList<WifiEntry> wifiList = new ArrayList<>();
    boolean wifiEnabled = false, wifiScanning = false;
    // AirPlay receiver linkage (io.github.jqssun.airplay)
    boolean airPlayInstalled = false, airPlayRunning = false;
    int airPlayConnections = 0;
    String airPlayName = "Play", airPlayTitle = "", airPlayMode = "", lastSyncedAirPlayName = "";
    long lastWifiScan = 0;
    String connectedSsid = "", connectedIp = "";
    final ArrayList<AppEntry> apps = new ArrayList<>();
    boolean appsLoaded = false, appsLoading = false, showSystemApps = false;
    final ArrayList<BluetoothDevice> foundBt = new ArrayList<>();
    boolean btScanning = false;
    final ArrayList<String> usbDevices = new ArrayList<>();
    final ArrayList<String> carrierList = new ArrayList<>();

    WifiManager wm;
    DlnaServer dlna;
    android.content.SharedPreferences prefs;
    BluetoothAdapter bt;
    AudioManager am;
    PackageManager pm;
    ConnectivityManager cm;

    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService exec = Executors.newCachedThreadPool();

    BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(intent.getAction())) {
                collectWifiResults();
            }
        }
    };

    BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null && !foundBt.contains(d)) {
                    foundBt.add(d);
                    if (catIdx == 1) rebuildContent(true);
                }
            }
        }
    };

    // toast
    String toastText = "";
    long toastUntil = 0;

    static final class WifiEntry extends Models.WifiEntry { }
    static final class AppEntry extends Models.AppEntry { }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        bt = BluetoothAdapter.getDefaultAdapter();
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        pm = getPackageManager();
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

        buildCategories();
        view = new SettingsView(this);
        setContentView(view);
        try {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } catch (Throwable ignore) {}

        try { registerReceiver(wifiReceiver, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)); } catch (Throwable ignore) {}
        try { registerReceiver(btReceiver, new IntentFilter(BluetoothDevice.ACTION_FOUND)); } catch (Throwable ignore) {}

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 100); } catch (Throwable ignore) {}
        }

        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE);
        dlna = DlnaServer.get();
        if (dlna == null) dlna = new DlnaServer(this);
        String savedName = prefs.getString("dlna_name", "");
        if (savedName != null && !savedName.isEmpty()) dlna.setFriendlyName(savedName);
        dlna.setListener(() -> {
            if (catIdx == 2) rebuildContent(true);
            view.invalidate();
        });
        CastService.startIfEnabled(this);

        loadCarrierList();
        refreshWifiState(false);
        refreshUsbDevices();
        rebuildContent(false);
        applyIntentCategory(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntentCategory(intent);
    }

    private void applyIntentCategory(Intent intent) {
        int target = -1;
        String action = intent == null ? null : intent.getAction();
        if (action != null) {
            if (action.contains("WIFI_SETTINGS") || action.contains("WIRELESS_SETTINGS")) target = 0;
            else if (action.contains("BLUETOOTH_SETTINGS")) target = 1;
            else if (action.contains("DISPLAY_SETTINGS") || action.contains("SOUND_SETTINGS")) target = 3;
            else if (action.contains("DEVICE_INFO_SETTINGS") || action.contains("DATE_SETTINGS") || action.contains("LOCALE_SETTINGS")) target = 4;
            else if (action.contains("APPLICATION")) target = 5;
            else if (action.contains("STORAGE_SETTINGS") || action.contains("MEMORY_CARD_SETTINGS")) target = 6;
            else if (action.contains("SECURITY_SETTINGS") || action.contains("PRIVACY_SETTINGS")) target = 7;
        }
        if (target < 0) target = 0;
        sidebarFocus = target;
        focusArea = AREA_SIDEBAR;
        switchCategory(target);
    }

    private void buildCategories() {
        cats.add(new Models.Category("network", "网络", "WLAN 与有线网络", Models.ICON_WIFI, 0xFF3B82F6, 0xFF1D4ED8));
        cats.add(new Models.Category("bluetooth", "蓝牙与配件", "蓝牙、遥控器与 USB 设备", Models.ICON_BT, 0xFF0EA5E9, 0xFF2563EB));
        cats.add(new Models.Category("cast", "推送与投屏", "AirPlay、DLNA 与投屏", Models.ICON_CAST, 0xFF22D3EE, 0xFF0891B2));
        cats.add(new Models.Category("display", "显示与声音", "画面、分辨率与音量", Models.ICON_DISPLAY, 0xFFFB923C, 0xFFEA580C));
        cats.add(new Models.Category("general", "通用", "关于本机、时间与更新", Models.ICON_GENERAL, 0xFFA78BFA, 0xFF7C3AED));
        cats.add(new Models.Category("apps", "应用", "已安装应用管理", Models.ICON_APPS, 0xFF4ADE80, 0xFF16A34A));
        cats.add(new Models.Category("storage", "存储", "内部存储空间", Models.ICON_STORAGE, 0xFFFACC15, 0xFFCA8A04));
        cats.add(new Models.Category("security", "安全与隐私", "权限、调试与运营商清理", Models.ICON_SECURITY, 0xFFF87171, 0xFFDC2626));
        cats.add(new Models.Category("system", "系统", "重启、关机与休眠", Models.ICON_SYSTEM, 0xFF94A3B8, 0xFF475569));
    }

    @Override protected void onResume() {
        super.onResume();
        refreshWifiState(false);
        refreshUsbDevices();
        rebuildContent(true);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(wifiReceiver); } catch (Throwable ignore) {}
        try { unregisterReceiver(btReceiver); } catch (Throwable ignore) {}
        exec.shutdownNow();
    }

    @Override public void onBackPressed() {
        if (overlay != OV_NONE) { closeOverlay(); return; }
        if (focusArea == AREA_CONTENT) { focusArea = AREA_SIDEBAR; sidebarPos = sidebarFocus; view.invalidate(); return; }
        super.onBackPressed();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int kc = e.getKeyCode();
        boolean nav = kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN
                || kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT
                || kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER
                || kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_MENU;
        if (nav) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) onKey(kc);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    // ===================== key handling =====================

    void onKey(int kc) {
        if (overlay != OV_NONE) { handleOverlayKey(kc); return; }
        if (focusArea == AREA_SIDEBAR) {
            if (kc == KeyEvent.KEYCODE_DPAD_UP) {
                sidebarFocus = Math.max(0, sidebarFocus - 1);
                switchCategory(sidebarFocus);
            } else if (kc == KeyEvent.KEYCODE_DPAD_DOWN) {
                sidebarFocus = Math.min(cats.size() - 1, sidebarFocus + 1);
                switchCategory(sidebarFocus);
            } else if (kc == KeyEvent.KEYCODE_DPAD_RIGHT || kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
                if (!flatRows.isEmpty()) {
                    focusArea = AREA_CONTENT;
                    view.ensureVisible(contentFocus);
                    view.invalidate();
                }
            } else if (kc == KeyEvent.KEYCODE_BACK) {
                finish();
            }
            return;
        }
        int n = flatRows.size();
        if (kc == KeyEvent.KEYCODE_DPAD_UP) {
            if (n > 0) { contentFocus = Math.max(0, contentFocus - 1); view.ensureVisible(contentFocus); view.invalidate(); }
        } else if (kc == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (n > 0) { contentFocus = Math.min(n - 1, contentFocus + 1); view.ensureVisible(contentFocus); view.invalidate(); }
        } else if (kc == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (n > 0) {
                Models.Row r = flatRows.get(contentFocus);
                if (r.type == Models.ROW_SLIDER && r.onRight != null) { r.onRight.run(); }
            }
        } else if (kc == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (n > 0) {
                Models.Row r = flatRows.get(contentFocus);
                if (r.type == Models.ROW_SLIDER && r.onLeft != null) { r.onLeft.run(); }
                else { focusArea = AREA_SIDEBAR; sidebarPos = sidebarFocus; view.invalidate(); }
            } else { focusArea = AREA_SIDEBAR; sidebarPos = sidebarFocus; view.invalidate(); }
        } else if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
            if (n > 0) activateRow(flatRows.get(contentFocus));
        } else if (kc == KeyEvent.KEYCODE_BACK) {
            focusArea = AREA_SIDEBAR; sidebarPos = sidebarFocus; view.invalidate();
        }
    }

    private void handleOverlayKey(int kc) {
        if (overlay == OV_KEYBOARD) {
            view.handleKeyboardKey(kc);
            return;
        }
        if (overlay == OV_CONFIRM) {
            if (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT) {
                ovFocus = 1 - ovFocus; view.invalidate();
            } else if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
                if (ovFocus == 1) { Runnable r = ovOnConfirm; closeOverlay(); if (r != null) r.run(); }
                else closeOverlay();
            } else if (kc == KeyEvent.KEYCODE_BACK) {
                closeOverlay();
            }
            return;
        }
        if (overlay == OV_OPTIONS) {
            int n = ovOptions == null ? 0 : ovOptions.length;
            if (kc == KeyEvent.KEYCODE_DPAD_UP) { ovFocus = Math.max(0, ovFocus - 1); view.invalidate(); }
            else if (kc == KeyEvent.KEYCODE_DPAD_DOWN) { ovFocus = Math.min(n - 1, ovFocus + 1); view.invalidate(); }
            else if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
                int idx = ovFocus; Runnable r = (ovActions != null && idx < ovActions.length) ? ovActions[idx] : null;
                closeOverlay();
                if (r != null) r.run();
            } else if (kc == KeyEvent.KEYCODE_BACK) closeOverlay();
            return;
        }
        if (overlay == OV_MESSAGE) {
            if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_BACK) closeOverlay();
        }
    }

    void switchCategory(int idx) {
        if (idx < 0 || idx >= cats.size()) return;
        boolean changed = idx != catIdx;
        catIdx = idx;
        sidebarFocus = idx;
        sidebarPos = idx;
        if (changed) {
            contentFocus = 0;
            contentPos = 0f;
            scrollCur = 0f; scrollTarget = 0f;
            rebuildContent(false);
        }
        if (idx == 0) scanWifiIfStale();
        else if (idx == 1) refreshBluetooth();
        else if (idx == 2) refreshCastState();
        else if (idx == 5) loadAppsIfNeeded();
        view.onCategoryChanged();
        view.invalidate();
    }

    // ===================== rows =====================

    void rebuildContent(boolean keepFocus) {
        ArrayList<Models.Group> ng;
        switch (catIdx) {
            case 0: ng = buildNetworkGroups(); break;
            case 1: ng = buildBluetoothGroups(); break;
            case 2: ng = buildCastGroups(); break;
            case 3: ng = buildDisplaySoundGroups(); break;
            case 4: ng = buildGeneralGroups(); break;
            case 5: ng = buildAppsGroups(); break;
            case 6: ng = buildStorageGroups(); break;
            case 7: ng = buildSecurityGroups(); break;
            default: ng = buildSystemGroups(); break;
        }
        groups = ng;
        flatRows.clear();
        for (Models.Group g : groups) flatRows.addAll(g.rows);
        if (!keepFocus) { contentFocus = 0; contentPos = 0f; }
        if (contentFocus >= flatRows.size()) contentFocus = Math.max(0, flatRows.size() - 1);
        if (contentPos >= flatRows.size()) contentPos = Math.max(0, flatRows.size() - 1);
        if (view != null) {
            view.onContentChanged(keepFocus);
            view.invalidate();
        }
    }

    private Models.Row row(int type, String title) { return new Models.Row(type); }

    private Models.Row info(String t, String v) {
        Models.Row r = new Models.Row(Models.ROW_INFO); r.title = t; r.value = v == null ? "" : v; return r;
    }

    private Models.Row action(String t, Runnable run) {
        Models.Row r = new Models.Row(Models.ROW_ACTION); r.title = t; r.onClick = run; return r;
    }

    private Models.Row nav(String t, String v, Runnable run) {
        Models.Row r = new Models.Row(Models.ROW_NAV); r.title = t; r.value = v; r.onClick = run; r.hasChevron = true; return r;
    }

    private Models.Row toggle(String t, boolean on, Runnable run) {
        Models.Row r = new Models.Row(Models.ROW_TOGGLE); r.title = t; r.toggle = on; r.onToggle = run; return r;
    }

    private void activateRow(Models.Row r) {
        if (r == null) return;
        if (r.type == Models.ROW_TOGGLE && r.onToggle != null) r.onToggle.run();
        else if ((r.type == Models.ROW_NAV || r.type == Models.ROW_ACTION) && r.onClick != null) r.onClick.run();
        else if (r.type == Models.ROW_SLIDER && r.onRight != null) r.onRight.run();
        else if (r.type == Models.ROW_WIFI) {
            if (r.tag instanceof WifiEntry) {
                WifiEntry e = (WifiEntry) r.tag;
                if (e.connected) showConnectedSheet();
                else if (e.secured) showKeyboard(e.ssid);
                else showConfirm("连接无线网络", "要连接到开放网络「" + e.ssid + "」吗？", "连接", () -> connectWifiNow(e.ssid, "", false));
            }
        } else if (r.type == Models.ROW_APP && r.tag instanceof AppEntry) {
            showAppSheet((AppEntry) r.tag);
        }
    }

    // ===================== Network =====================

    private ArrayList<Models.Group> buildNetworkGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group g = new Models.Group("WLAN");
        g.add(toggle("无线局域网", wifiEnabled, () -> setWifiEnabled(!wifiEnabled)));
        if (connectedSsid != null && !connectedSsid.isEmpty()) {
            Models.Row cur = info("当前网络", connectedSsid + (connectedIp.isEmpty() ? "" : "  ·  " + connectedIp));
            g.add(cur);
        } else {
            g.add(info("当前网络", wifiEnabled ? "未连接" : "已关闭"));
        }
        gs.add(g);

        Models.Group g2 = new Models.Group("网络详情");
        String ethIp = getIpv4("eth0");
        g2.add(info("有线网络", ethIp == null ? "未连接" : "已连接  ·  " + ethIp));
        if (connectedSsid != null && !connectedSsid.isEmpty()) {
            g2.add(info("IP 地址", connectedIp.isEmpty() ? "--" : connectedIp));
            g2.add(info("路由器", orDash(getWifiGateway())));
            g2.add(info("DNS", orDash(getWifiDns())));
            g2.add(info("MAC 地址", orDash(getWifiMac())));
            g2.add(action("忽略此网络", this::forgetWifi));
        }
        gs.add(g2);

        Models.Group g3 = new Models.Group(wifiScanning ? "附近的网络  ·  正在搜索…" : "附近的网络");
        g3.add(action("重新扫描", this::scanWifi));
        if (wifiList.isEmpty()) {
            if (!wifiScanning) g3.add(info("未发现网络", wifiEnabled ? "请稍候重试" : "请先开启无线局域网"));
        } else {
            for (WifiEntry e : wifiList) {
                Models.Row r = new Models.Row(Models.ROW_WIFI);
                r.title = e.ssid; r.tag = e; r.value = e.bssid;
                r.toggle = e.secured; // used as lock flag in drawing
                r.checked = e.connected;
                r.sub = signalText(e.level);
                g3.add(r);
            }
        }
        gs.add(g3);
        return gs;
    }

    void refreshWifiState(boolean rebuild) {
        try {
            Object en = wm == null ? null : invoke(wm, "isWifiEnabled");
            wifiEnabled = en instanceof Boolean && (Boolean) en;
            WifiInfo wi = wm == null ? null : (WifiInfo) invoke(wm, "getConnectionInfo");
            String ssid = "";
            String ip = "";
            if (wi != null) {
                ssid = wi.getSSID();
                if (ssid == null) ssid = "";
                if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) ssid = ssid.substring(1, ssid.length() - 1);
                if ("<unknown ssid>".equals(ssid) || "0x".equals(ssid)) ssid = "";
                int ipInt = wi.getIpAddress();
                if (ipInt != 0) ip = (ipInt & 0xff) + "." + ((ipInt >> 8) & 0xff) + "." + ((ipInt >> 16) & 0xff) + "." + ((ipInt >> 24) & 0xff);
            }
            connectedSsid = ssid;
            connectedIp = ip;
            if (cats.size() > 0) {
                cats.get(0).subtitle = ssid.isEmpty() ? "WLAN 与有线网络" : "已连接 " + ssid;
            }
            if (rebuild && catIdx == 0) rebuildContent(true);
        } catch (Throwable ignore) {}
    }

    void collectWifiResults() {
        if (catIdx == 0 && System.currentTimeMillis() - lastWifiScan > 8000) scanWifi();
    }

    void scanWifiIfStale() {
        if (!wifiEnabled) { refreshWifiState(false); return; }
        if (System.currentTimeMillis() - lastWifiScan > 8000) scanWifi();
    }

    void scanWifi() {
        if (wifiScanning) return;
        wifiScanning = true;
        lastWifiScan = System.currentTimeMillis();
        if (catIdx == 0) rebuildContent(true);
        view.animateSpin();
        exec.execute(() -> {
            ArrayList<WifiEntry> list = new ArrayList<>();
            try {
                try { Settings.Secure.putInt(getContentResolver(), "location_mode", 3); } catch (Throwable e) { android.util.Log.w("TvScan", "loc", e); }
                if (wm != null) {
                    try { Object r = invoke(wm, "startScan"); android.util.Log.d("TvScan", "startScan=" + r); } catch (Throwable e) { android.util.Log.w("TvScan", "startScan err", e); }
                    Object res = null;
                    for (int attempt = 0; attempt < 8; attempt++) {
                        Thread.sleep(600);
                        try { res = invoke(wm, "getScanResults"); android.util.Log.d("TvScan", "getScanResults try=" + attempt + " size=" + (res instanceof List ? ((List<?>) res).size() : -1)); } catch (Throwable e) { android.util.Log.w("TvScan", "getScanResults err", e); }
                        if (res instanceof List && !((List<?>) res).isEmpty()) break;
                    }
                    if (res instanceof List) {
                        List<?> raw = (List<?>) res;
                        Map<String, WifiEntry> best = new HashMap<>();
                        for (Object o : raw) {
                            if (!(o instanceof ScanResult)) continue;
                            ScanResult sr = (ScanResult) o;
                            if (sr.SSID == null || sr.SSID.isEmpty()) continue;
                            WifiEntry e = new WifiEntry();
                            e.ssid = sr.SSID; e.bssid = sr.BSSID == null ? "" : sr.BSSID;
                            e.level = (sr.level / 2) - 100;
                            e.freq = sr.frequency;
                            e.secured = sr.capabilities != null && (sr.capabilities.contains("WPA") || sr.capabilities.contains("WEP") || sr.capabilities.contains("WPS") && sr.capabilities.contains("PSK"));
                            if (sr.capabilities != null && sr.capabilities.contains("WPA")) e.secured = true;
                            WifiEntry old = best.get(e.ssid);
                            if (old == null || e.level > old.level) best.put(e.ssid, e);
                        }
                        list.addAll(best.values());
                    }
                }
            } catch (Throwable ignore) {}
            if (list.isEmpty()) {
                list.addAll(parseIwScan(root("iw dev wlan0 scan")));
            }
            if (connectedSsid != null && !connectedSsid.isEmpty()) {
                for (WifiEntry e : list) if (connectedSsid.equals(e.ssid)) e.connected = true;
            }
            Collections.sort(list, (a, b) -> Integer.compare(b.level, a.level));
            final ArrayList<WifiEntry> fl = list;
            ui.post(() -> {
                wifiList.clear(); wifiList.addAll(fl);
                wifiScanning = false;
                refreshWifiState(false);
                if (catIdx == 0) rebuildContent(true);
                view.invalidate();
            });
        });
    }

    private ArrayList<WifiEntry> parseIwScan(String out) {
        ArrayList<WifiEntry> list = new ArrayList<>();
        if (out == null || out.isEmpty()) return list;
        Map<String, WifiEntry> best = new HashMap<>();
        WifiEntry cur = null;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (line.startsWith("BSS ")) {
                if (cur != null && cur.ssid != null && !cur.ssid.isEmpty()) putBest(best, cur);
                cur = new WifiEntry();
                cur.secured = false;
            } else if (cur != null) {
                if (t.startsWith("freq:")) {
                    String v = t.substring(5).trim();
                    try { cur.freq = (int) Double.parseDouble(v.split(" ")[0]); } catch (Throwable ignore) {}
                } else if (t.startsWith("signal:")) {
                    String v = t.substring(7).trim();
                    try { cur.level = (int) Double.parseDouble(v.split(" ")[0]); } catch (Throwable ignore) {}
                } else if (t.startsWith("SSID:")) {
                    cur.ssid = t.substring(5).trim();
                } else if (t.startsWith("capability:")) {
                    if (t.contains("Privacy")) cur.secured = true;
                } else if (t.startsWith("RSN:") || t.startsWith("WPA:")) {
                    cur.secured = true;
                }
            }
        }
        if (cur != null && cur.ssid != null && !cur.ssid.isEmpty()) putBest(best, cur);
        list.addAll(best.values());
        return list;
    }

    private void putBest(Map<String, WifiEntry> best, WifiEntry e) {
        WifiEntry old = best.get(e.ssid);
        if (old == null || e.level > old.level) best.put(e.ssid, e);
    }

    void setWifiEnabled(boolean on) {
        toast(on ? "正在开启无线局域网…" : "正在关闭无线局域网…");
        exec.execute(() -> {
            try {
                if (wm != null) invoke(wm, "setWifiEnabled", on);
            } catch (Throwable t) {
                root("svc wifi " + (on ? "enable" : "disable"));
            }
            try { Thread.sleep(1800); } catch (InterruptedException ignore) {}
            ui.post(() -> {
                refreshWifiState(false);
                if (catIdx == 0) rebuildContent(true);
                if (on) scanWifi();
                view.invalidate();
            });
        });
    }

    void connectWifiNow(String ssid, String pass, boolean secure) {
        toast("正在连接「" + ssid + "」…");
        exec.execute(() -> {
            boolean ok = false;
            String err = null;
            try {
                if (wm == null) throw new IllegalStateException("WifiManager 不可用");
                if (!wm.isWifiEnabled()) {
                    wm.setWifiEnabled(true);
                    for (int i = 0; i < 10 && !wm.isWifiEnabled(); i++) Thread.sleep(400);
                }
                WifiConfiguration cfg = new WifiConfiguration();
                cfg.SSID = "\"" + ssid + "\"";
                if (secure) {
                    cfg.preSharedKey = "\"" + pass + "\"";
                    cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                    cfg.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
                    cfg.allowedProtocols.set(WifiConfiguration.Protocol.WPA);
                    cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
                    cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
                    cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
                    cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.TKIP);
                } else {
                    cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                }

                boolean invoked = frameworkConnect(cfg);
                android.util.Log.i("TvWifi", "connect " + ssid + " invoked=" + invoked);
                for (int i = 0; i < 24; i++) {
                    Thread.sleep(600);
                    refreshWifiState(false);
                    if (ssid.equals(connectedSsid)) { ok = true; break; }
                }
                if (!ok) {
                    android.util.Log.w("TvWifi", "primary connect did not complete, fallback for " + ssid);
                    fallbackConnect(cfg);
                    for (int i = 0; i < 20; i++) {
                        Thread.sleep(600);
                        refreshWifiState(false);
                        if (ssid.equals(connectedSsid)) { ok = true; break; }
                    }
                }
            } catch (Throwable t) {
                err = t.getMessage();
                android.util.Log.e("TvWifi", "connect error", t);
            }
            final boolean fok = ok;
            final String ferr = err;
            ui.post(() -> {
                toast(fok ? "已连接到「" + ssid + "」" : (ferr != null ? "连接出错：" + ferr : "连接失败，请检查密码后重试"));
                refreshWifiState(false);
                if (catIdx == 0) rebuildContent(true);
                view.invalidate();
            });
        });
    }

    private boolean frameworkConnect(WifiConfiguration cfg) {
        try {
            Class<?> alCls = Class.forName("android.net.wifi.WifiManager$ActionListener");
            Method conn = WifiManager.class.getMethod("connect", WifiConfiguration.class, alCls);
            Object listener = java.lang.reflect.Proxy.newProxyInstance(alCls.getClassLoader(), new Class<?>[]{alCls},
                    (proxy, method, args) -> {
                        android.util.Log.d("TvWifi", "connect listener " + method.getName() + " " + java.util.Arrays.toString(args));
                        return null;
                    });
            conn.invoke(wm, cfg, listener);
            return true;
        } catch (Throwable t) {
            android.util.Log.w("TvWifi", "framework connect() unavailable", t);
            return false;
        }
    }

    private void fallbackConnect(WifiConfiguration cfg) throws Exception {
        String quoted = cfg.SSID;
        List<WifiConfiguration> list = wm.getConfiguredNetworks();
        WifiConfiguration existing = null;
        if (list != null) {
            for (WifiConfiguration c : list) if (quoted.equals(c.SSID)) { existing = c; break; }
        }
        int netId = -1;
        if (existing != null) {
            existing.preSharedKey = cfg.preSharedKey;
            existing.allowedKeyManagement = cfg.allowedKeyManagement;
            existing.allowedProtocols = cfg.allowedProtocols;
            existing.allowedPairwiseCiphers = cfg.allowedPairwiseCiphers;
            existing.allowedGroupCiphers = cfg.allowedGroupCiphers;
            existing.wepKeys = cfg.wepKeys;
            netId = wm.updateNetwork(existing);
            if (netId == -1) netId = existing.networkId;
        } else {
            netId = wm.addNetwork(cfg);
        }
        if (netId == -1) {
            android.util.Log.w("TvWifi", "fallback netId=-1");
            return;
        }
        if (list != null) {
            for (WifiConfiguration c : list) {
                if (c.networkId != netId) {
                    try { wm.disableNetwork(c.networkId); } catch (Throwable ignore) {}
                }
            }
        }
        try { wm.disconnect(); } catch (Throwable ignore) {}
        Thread.sleep(400);
        wm.enableNetwork(netId, true);
        try { wm.reconnect(); } catch (Throwable ignore) {}
    }

    void forgetWifi() {
        showConfirm("忽略此网络", "将断开并忘记「" + connectedSsid + "」？", "忽略", () -> {
            exec.execute(() -> {
                try {
                    Object cfg = invoke(wm, "getConfiguredNetworks");
                    if (cfg instanceof List) {
                        for (Object o : (List<?>) cfg) {
                            if (o instanceof WifiConfiguration) {
                                WifiConfiguration wc = (WifiConfiguration) o;
                                if (wc.SSID != null && wc.SSID.contains(connectedSsid)) {
                                    try { invoke(wm, "removeNetwork", wc.networkId); } catch (Throwable ignore) {}
                                }
                            }
                        }
                    }
                    try { invoke(wm, "disconnect"); } catch (Throwable ignore) {}
                } catch (Throwable ignore) {}
                try { Thread.sleep(800); } catch (InterruptedException ignore) {}
                ui.post(() -> { refreshWifiState(false); if (catIdx == 0) rebuildContent(true); toast("已忽略网络"); });
            });
        });
    }

    void showConnectedSheet() {
        String[] opts = {"忽略此网络", "重新连接", "取消"};
        Runnable[] runs = {this::forgetWifi, () -> connectWifiNow(connectedSsid, "", false), null};
        // re-connect requires psk; use framework reconnect instead
        runs[1] = () -> {
            exec.execute(() -> { try { invoke(wm, "reconnect"); } catch (Throwable ignore) {} });
            toast("正在重新连接…");
        };
        showOptions("当前网络  ·  " + connectedSsid, opts, 2, runs);
    }

    private String getWifiMac() {
        try {
            NetworkInterface ni = NetworkInterface.getByName("wlan0");
            if (ni != null && ni.getHardwareAddress() != null) {
                StringBuilder sb = new StringBuilder();
                for (byte b : ni.getHardwareAddress()) {
                    if (sb.length() > 0) sb.append(":");
                    sb.append(String.format("%02X", b));
                }
                return sb.toString();
            }
        } catch (Throwable ignore) {}
        return null;
    }

    private String getWifiGateway() {
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    LinkProperties lp = cm.getLinkProperties(n);
                    if (lp != null) {
                        for (RouteInfo ri : lp.getRoutes()) {
                            if (ri.isDefaultRoute() && ri.getGateway() != null) return ri.getGateway().getHostAddress();
                        }
                    }
                }
            }
        } catch (Throwable ignore) {}
        return null;
    }

    private String getWifiDns() {
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    LinkProperties lp = cm.getLinkProperties(n);
                    if (lp != null) {
                        StringBuilder sb = new StringBuilder();
                        for (InetAddress a : lp.getDnsServers()) {
                            if (sb.length() > 0) sb.append("  ");
                            sb.append(a.getHostAddress());
                        }
                        if (sb.length() > 0) return sb.toString();
                    }
                }
            }
        } catch (Throwable ignore) {}
        return null;
    }

    static String orDash(String s) { return (s == null || s.isEmpty()) ? "--" : s; }

    static String signalText(int dbm) {
        if (dbm >= -60) return "强";
        if (dbm >= -75) return "中";
        return "弱";
    }

    static String getIpv4(String iface) {
        try {
            NetworkInterface ni = NetworkInterface.getByName(iface);
            if (ni == null || !ni.isUp()) return null;
            Enumeration<InetAddress> en = ni.getInetAddresses();
            while (en.hasMoreElements()) {
                InetAddress a = en.nextElement();
                if (a instanceof Inet4Address) return a.getHostAddress();
            }
        } catch (Throwable ignore) {}
        return null;
    }

    // ===================== Bluetooth & accessories =====================

    void refreshBluetooth() {
        refreshUsbDevices();
        if (catIdx == 1) rebuildContent(true);
    }

    void refreshUsbDevices() {
        usbDevices.clear();
        String out = sh("for d in /sys/bus/usb/devices/*; do if [ -f $d/idVendor ]; then echo $(cat $d/idVendor 2>/dev/null) $(cat $d/idProduct 2>/dev/null) $(cat $d/product 2>/dev/null); fi; done");
        if (out != null) {
            for (String l : out.split("\n")) {
                l = l.trim();
                if (!l.isEmpty() && !l.contains("1d6b 0002")) usbDevices.add(l);
            }
        }
    }

    private ArrayList<Models.Group> buildBluetoothGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group g = new Models.Group("蓝牙");
        if (bt == null) {
            g.add(info("蓝牙", "此设备不支持蓝牙"));
        } else {
            g.add(toggle("蓝牙", bt.isEnabled(), () -> {
                if (bt.isEnabled()) { try { bt.cancelDiscovery(); } catch (Throwable ignore) {} bt.disable(); }
                else { try { invoke(bt, "enable"); } catch (Throwable t) { root("svc bluetooth enable"); } }
                ui.postDelayed(() -> { if (catIdx == 1) rebuildContent(true); }, 900);
            }));
            g.add(action("搜索附近的蓝牙设备", this::startBtDiscovery));
            g.add(info("已配对的设备", String.valueOf(bt.getBondedDevices() == null ? 0 : bt.getBondedDevices().size())));
        }
        gs.add(g);

        if (bt != null && bt.getBondedDevices() != null && !bt.getBondedDevices().isEmpty()) {
            Models.Group gb = new Models.Group("已配对");
            for (BluetoothDevice d : bt.getBondedDevices()) {
                String name = null;
                try { name = d.getName(); } catch (Throwable ignore) {}
                final String label = (name == null || name.isEmpty()) ? d.getAddress() : name;
                // 只有已配对设备：按确定 → 确认 → 解除配对（removeBond 反射调用）
                gb.add(nav(label, "已配对 · 按确定解除", () ->
                        showConfirm("解除配对", "确定要解除与「" + label + "」的配对吗？", "解除", () -> unpairBt(d, label), 0)));
            }
            gs.add(gb);
        }
        if (btScanning || !foundBt.isEmpty()) {
            Models.Group gf = new Models.Group(btScanning ? "附近的设备  ·  正在搜索…" : "附近的设备");
            for (BluetoothDevice d : foundBt) {
                String name = null;
                try { name = d.getName(); } catch (Throwable ignore) {}
                final String addr = d.getAddress();
                final String label = (name == null || name.isEmpty()) ? addr : name;
                Models.Row r = new Models.Row(Models.ROW_NAV);
                r.title = label; r.value = "点击配对"; r.hasChevron = true;
                r.onClick = () -> {
                    try { boolean ok = d.createBond(); toast(ok ? "正在配对「" + label + "」…" : "配对请求失败"); }
                    catch (Throwable t) { toast("配对失败"); }
                };
                gf.add(r);
            }
            gs.add(gf);
        }
        Models.Group gu = new Models.Group("USB 设备");
        if (usbDevices.isEmpty()) gu.add(info("已连接", "无"));
        else for (String u : usbDevices) gu.add(info(u, "已连接"));
        gs.add(gu);
        return gs;
    }

    private long lastUnpairAt = 0;
    private String lastUnpairAddr = "";

    /** Unpair a bonded Bluetooth device (BluetoothDevice.removeBond() is a hidden API; reflection). */
    void unpairBt(BluetoothDevice d, String label) {
        // guard against repeated activations / key repeat unpairing a device more than once
        long now = android.os.SystemClock.elapsedRealtime();
        String addr = d.getAddress();
        if (addr != null && addr.equals(lastUnpairAddr) && now - lastUnpairAt < 3000) return;
        lastUnpairAddr = addr == null ? "" : addr;
        lastUnpairAt = now;
        boolean ok = false;
        try {
            java.lang.reflect.Method m = BluetoothDevice.class.getMethod("removeBond");
            ok = Boolean.TRUE.equals(m.invoke(d));
        } catch (Throwable t) {
            android.util.Log.w("Bt", "removeBond failed", t);
        }
        toast(ok ? "已解除配对「" + label + "」" : "解除配对失败");
        ui.postDelayed(() -> { if (catIdx == 1) rebuildContent(true); }, 800);
    }

    void startBtDiscovery() {
        if (bt == null) { toast("此设备不支持蓝牙"); return; }
        if (!bt.isEnabled()) { toast("请先开启蓝牙"); return; }
        foundBt.clear();
        btScanning = true;
        try { bt.cancelDiscovery(); } catch (Throwable ignore) {}
        try { bt.startDiscovery(); } catch (Throwable t) { toast("无法搜索蓝牙设备"); btScanning = false; return; }
        rebuildContent(true);
        ui.postDelayed(() -> {
            try { bt.cancelDiscovery(); } catch (Throwable ignore) {}
            btScanning = false;
            if (catIdx == 1) rebuildContent(true);
            view.invalidate();
        }, 12000);
    }

    // ===================== Cast (AirPlay / DLNA) =====================

    static final String AP_PKG = "io.github.jqssun.airplay";
    static final String AP_RECEIVER = "io.github.jqssun.airplay.ControlReceiver";
    static final String AP_STATUS_URI = "content://io.github.jqssun.airplay.status";
    static final String AP_CONTROL_START = "io.github.jqssun.airplay.CONTROL_START";
    static final String AP_CONTROL_STOP = "io.github.jqssun.airplay.CONTROL_STOP";
    static final String AP_CONTROL_SET_NAME = "io.github.jqssun.airplay.CONTROL_SET_NAME";

    void refreshCastState() {
        dlna = DlnaServer.get();
        if (dlna == null) dlna = new DlnaServer(this);
        refreshAirPlayState();
        rebuildContent(true);
    }

    boolean isAirPlayInstalled() {
        try { return pm.getPackageInfo(AP_PKG, 0) != null; } catch (Throwable t) { return false; }
    }

    void refreshAirPlayState() {
        airPlayInstalled = isAirPlayInstalled();
        airPlayRunning = false; airPlayConnections = 0; airPlayName = ""; airPlayTitle = ""; airPlayMode = "";
        if (!airPlayInstalled) return;
        Cursor c = null;
        try {
            c = getContentResolver().query(Uri.parse(AP_STATUS_URI), null, null, null, null);
            if (c != null && c.moveToFirst()) {
                JSONObject o = new JSONObject(c.getString(0));
                airPlayRunning = o.optBoolean("running", false);
                airPlayConnections = o.optInt("connections", 0);
                airPlayName = o.optString("serverName", "");
                airPlayTitle = o.optString("title", "");
                String artist = o.optString("artist", "");
                if (!airPlayTitle.isEmpty() && !artist.isEmpty()) airPlayTitle = airPlayTitle + " · " + artist;
                if (o.optBoolean("audioOnly", false)) airPlayMode = "audio";
                else if (o.optBoolean("mirroring", false)) airPlayMode = "mirroring";
                else if (o.optBoolean("videoPlayback", false)) airPlayMode = "video";
            }
        } catch (Throwable ignore) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignore) {}
        }
    }

    void sendAirPlayControl(String action, String value) {
        try {
            Intent i = new Intent(action);
            i.setComponent(new ComponentName(AP_PKG, AP_RECEIVER));
            if (value != null) i.putExtra("value", value);
            sendBroadcast(i);
        } catch (Throwable ignore) {}
    }

    void setAirPlayEnabled(boolean on) {
        if (!isAirPlayInstalled()) { toast("尚未安装 AirPlay 接收器"); return; }
        toast(on ? "正在开启 AirPlay 接收…" : "正在关闭 AirPlay 接收…");
        exec.execute(() -> {
            sendAirPlayControl(on ? AP_CONTROL_START : AP_CONTROL_STOP, null);
            for (int i = 0; i < 10; i++) {
                try { Thread.sleep(400); } catch (InterruptedException ignore) {}
                refreshAirPlayState();
                if (airPlayRunning == on) break;
            }
            final boolean ok = airPlayRunning == on;
            ui.post(() -> {
                toast(on ? (ok ? "AirPlay 接收已开启" : "AirPlay 开启失败") : (ok ? "AirPlay 接收已关闭" : "AirPlay 关闭失败"));
                if (catIdx == 2) rebuildContent(true);
                view.invalidate();
            });
        });
    }

    void launchAirPlay() {
        if (!isAirPlayInstalled()) {
            showMessage("AirPlay 接收器", "尚未安装 AirPlay 接收器组件。\n请先通过 ADB 安装 AirPlay 接收器（支持 AirPlay 2、屏幕镜像和音频）。");
            return;
        }
        try {
            Intent i = pm.getLaunchIntentForPackage(AP_PKG);
            if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); refreshCastState(); }
            else toast("无法打开 AirPlay 接收器");
        } catch (Throwable t) { toast("无法打开 AirPlay 接收器"); }
    }

    void syncAirPlayName() { syncAirPlayName(true); }

    void syncAirPlayName(boolean showToast) {
        if (!isAirPlayInstalled()) {
            if (showToast) toast("尚未安装 AirPlay 接收器");
            return;
        }
        String name = dlna != null ? dlna.getFriendlyName() : "Play";
        sendAirPlayControl(AP_CONTROL_SET_NAME, name);
        lastSyncedAirPlayName = name;
        airPlayName = name;
        if (showToast) {
            toast("已将设备名称同步到 AirPlay：「" + name + "」");
            ui.postDelayed(() -> {
                refreshAirPlayState();
                if (catIdx == 2) rebuildContent(true);
                view.invalidate();
            }, 2200);
        }
    }

    private ArrayList<Models.Group> buildCastGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        boolean air = isAirPlayInstalled();
        DlnaServer srv = DlnaServer.get();
        if (srv == null) srv = dlna;
        boolean running = srv != null && srv.isRunning();
        String name = srv == null ? "Play" : srv.getFriendlyName();

        // keep AirPlay's advertised name in sync with the unified device name in settings
        if (air && airPlayName != null && !airPlayName.isEmpty() && name != null && !name.isEmpty()
                && !airPlayName.equals(name) && !name.equals(lastSyncedAirPlayName)) {
            sendAirPlayControl(AP_CONTROL_SET_NAME, name);
            lastSyncedAirPlayName = name;
            airPlayName = name;
        }

        Models.Group g1 = new Models.Group("AirPlay 2 接收");
        if (air) {
            g1.add(toggle("AirPlay 接收", airPlayRunning, () -> setAirPlayEnabled(!airPlayRunning)));
            String st;
            if (!airPlayRunning) {
                st = "已关闭";
            } else {
                st = "运行中";
                if (airPlayConnections > 0) {
                    st += "  ·  已连接 " + airPlayConnections + " 台";
                    if (airPlayTitle != null && !airPlayTitle.isEmpty()) st += "  ·  " + airPlayTitle;
                    else if ("mirroring".equals(airPlayMode)) st += "  ·  正在镜像";
                    else if ("video".equals(airPlayMode)) st += "  ·  正在播放视频";
                    else if ("audio".equals(airPlayMode)) st += "  ·  正在播放音频";
                } else {
                    st += "  ·  等待连接";
                }
            }
            g1.add(info("服务状态", st));
            g1.add(info("设备名称", (airPlayName == null || airPlayName.isEmpty()) ? name : airPlayName));
            g1.add(nav("AirPlay 接收器", "点击打开界面", this::launchAirPlay));
        } else {
            g1.add(nav("AirPlay 接收器", "未安装", this::launchAirPlay));
            g1.add(info("服务状态", "未安装 AirPlay 接收器组件"));
        }
        g1.add(action("同步设备名称到 AirPlay", this::syncAirPlayName));
        g1.add(info("支持功能", "AirPlay 2  ·  屏幕镜像  ·  音频  ·  视频"));
        gs.add(g1);

        Models.Group g2 = new Models.Group("DLNA 媒体接收");
        g2.add(toggle("DLNA 接收", running, () -> setDlnaEnabled(!(DlnaServer.get() != null && DlnaServer.get().isRunning()))));
        g2.add(nav("投屏接收界面", "打开等待投屏页", () -> {
            try { CastPlayerActivity.launch(this, "", "", "", "audio", "", "", ""); } catch (Throwable t) { toast("无法打开投屏界面"); }
        }));
        g2.add(nav("设备名称", name, this::showDlnaNameOptions));
        g2.add(info("服务状态", running ? "正在运行  ·  " + DlnaServer.getLocalIp() + ":" + srv.getPort() : "已关闭"));
        if (running && srv != null && !"NO_MEDIA_PRESENT".equals(srv.getTransportState())) {
            String st = srv.getTransportState();
            if ("PLAYING".equals(st)) st = "正在播放";
            else if ("PAUSED_PLAYBACK".equals(st)) st = "已暂停";
            else if ("STOPPED".equals(st)) st = "已停止";
            String title = srv.getCurrentTitle() == null || srv.getCurrentTitle().isEmpty() ? "" : " · " + srv.getCurrentTitle();
            g2.add(info("当前媒体", st + title));
            g2.add(action("停止当前播放", () -> { CastPlayerActivity.stop(); toast("已停止播放"); }));
        }
        gs.add(g2);

        Models.Group g3 = new Models.Group("投屏与推送");
        g3.add(nav("如何使用", "iPhone / Android 投屏指南", () -> showMessage("投屏与推送",
                "AirPlay（iPhone / iPad / Mac）\n打开控制中心 → 屏幕镜像 / 音频，选择「" + name + "」即可。\n\n" +
                "DLNA 音乐与视频（Android / 音乐 App）\n在支持 DLNA 的应用中选择「投屏 / 播放到设备」，选择「" + name + "」。\n\n" +
                "支持音乐、视频、图片推送，播放时自动全屏显示。")));
        String apInfo;
        if (!air) apInfo = "未安装";
        else if (!airPlayRunning) apInfo = "已关闭";
        else if (airPlayConnections > 0) apInfo = "已连接 " + airPlayConnections + " 台设备";
        else apInfo = "运行中  ·  等待连接";
        g3.add(info("AirPlay", apInfo));
        g3.add(info("DLNA", running ? "音乐 / 视频 / 图片接收中" : "已关闭"));
        gs.add(g3);
        return gs;
    }

    void setDlnaEnabled(boolean on) {
        prefs.edit().putBoolean("dlna_enabled", on).apply();
        DlnaServer srv = DlnaServer.get();
        if (srv == null) srv = dlna;
        if (on) {
            if (srv != null && !srv.isRunning()) srv.start();
            try {
                Intent i = new Intent(this, CastService.class);
                startForegroundService(i);
            } catch (Throwable ignore) {}
            toast("DLNA 媒体接收已开启");
        } else {
            if (srv != null && srv.isRunning()) srv.stop();
            try { stopService(new Intent(this, CastService.class)); } catch (Throwable ignore) {}
            toast("DLNA 媒体接收已关闭");
        }
        ui.postDelayed(() -> { if (catIdx == 2) rebuildContent(true); view.invalidate(); }, 300);
    }

    void showDlnaNameOptions() {
        final String[] names = {"Play", "客厅电视", "Apple TV", "书房电视", "卧室电视", "会议室电视"};
        String cur = dlna == null ? "Play" : dlna.getFriendlyName();
        int sel = 0;
        for (int i = 0; i < names.length; i++) if (names[i].equals(cur)) sel = i;
        Runnable[] runs = new Runnable[names.length];
        for (int i = 0; i < names.length; i++) {
            final String n = names[i];
            runs[i] = () -> {
                prefs.edit().putString("dlna_name", n).apply();
                DlnaServer srv = DlnaServer.get() != null ? DlnaServer.get() : dlna;
                if (srv != null) srv.setFriendlyName(n);
                boolean synced = false;
                if (isAirPlayInstalled()) { syncAirPlayName(false); synced = true; }
                toast("设备名称已设为「" + n + "」" + (synced ? "，已同步到 AirPlay" : ""));
                ui.postDelayed(() -> { refreshAirPlayState(); if (catIdx == 2) rebuildContent(true); view.invalidate(); }, synced ? 2200 : 300);
            };
        }
        showOptions("设备名称", names, sel, runs);
    }

    // ===================== Display & Sound =====================

    private ArrayList<Models.Group> buildDisplaySoundGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group g = new Models.Group("显示");
        String size = currentWmSize();
        String[] resLabels = {"默认（物理分辨率）", "1920 × 1080", "1600 × 900", "1280 × 720"};
        String[] resCmds = {"wm size reset", "wm size 1920x1080", "wm size 1600x900", "wm size 1280x720"};
        g.add(nav("界面分辨率", size, () -> showOptions("界面分辨率", resLabels, -1, idxList(resCmds))));
        long timeout = Settings.System.getLong(getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 60000);
        g.add(nav("屏幕休眠", timeoutText(timeout), () -> showTimeoutOptions()));
        gs.add(g);

        Models.Group gsnd = new Models.Group("声音");
        final int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        final int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        Models.Row vol = new Models.Row(Models.ROW_SLIDER);
        vol.title = "媒体音量";
        vol.progress = max <= 0 ? 0 : (float) cur / (float) max;
        vol.progressText = (cur == 0 ? "静音" : String.valueOf(cur)) + " / " + max;
        vol.onLeft = () -> changeVolume(-1);
        vol.onRight = () -> changeVolume(1);
        gsnd.add(vol);
        gsnd.add(toggle("静音", cur == 0, () -> {
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(1, max / 2), 0);
            else am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            rebuildContent(true);
        }));
        boolean se = Settings.System.getInt(getContentResolver(), Settings.System.SOUND_EFFECTS_ENABLED, 1) == 1;
        gsnd.add(toggle("按键提示音", se, () -> {
            int nv = se ? 0 : 1;
            root("settings put system sound_effects_enabled " + nv);
            ui.postDelayed(() -> rebuildContent(true), 250);
        }));
        gs.add(gsnd);

        Models.Group ginfo = new Models.Group("音频信息");
        ginfo.add(info("输出设备", "HDMI / 电视扬声器"));
        ginfo.add(info("音效模式", "标准"));
        gs.add(ginfo);
        return gs;
    }

    private Runnable[] idxList(String[] cmds) {
        Runnable[] r = new Runnable[cmds.length];
        for (int i = 0; i < cmds.length; i++) {
            final String cmd = cmds[i];
            r[i] = () -> exec.execute(() -> {
                root(cmd);
                ui.post(() -> {
                    toast("已切换分辨率");
                    recalcViewSize();
                    rebuildContent(true);
                    view.invalidate();
                });
            });
        }
        return r;
    }

    private void recalcViewSize() {
        // view measures itself on layout; request a fresh layout pass
        view.requestLayout();
    }

    private String currentWmSize() {
        String out = root("wm size");
        if (out == null) out = sh("wm size");
        if (out == null) return "--";
        String override = null, physical = null;
        for (String l : out.split("\n")) {
            if (l.contains("Override size:")) override = l.substring(l.indexOf(":") + 1).trim();
            if (l.contains("Physical size:")) physical = l.substring(l.indexOf(":") + 1).trim();
        }
        if (override != null && !override.isEmpty()) return override + " (自定义)";
        return physical == null ? "--" : physical;
    }

    private String timeoutText(long ms) {
        if (ms <= 0 || ms > 1800000) return "永不";
        if (ms == 30000) return "30 秒";
        if (ms == 60000) return "1 分钟";
        if (ms == 120000) return "2 分钟";
        if (ms == 300000) return "5 分钟";
        if (ms == 600000) return "10 分钟";
        if (ms == 1800000) return "30 分钟";
        return (ms / 60000) + " 分钟";
    }

    private void showTimeoutOptions() {
        final long[] vals = {30000, 60000, 120000, 300000, 600000, 1800000, 2147483647L};
        String[] labels = {"30 秒", "1 分钟", "2 分钟", "5 分钟", "10 分钟", "30 分钟", "永不"};
        Runnable[] runs = new Runnable[vals.length];
        for (int i = 0; i < vals.length; i++) {
            final long v = vals[i];
            runs[i] = () -> {
                root("settings put system screen_off_timeout " + v);
                toast("屏幕休眠已设为 " + timeoutText(v));
                ui.postDelayed(() -> rebuildContent(true), 250);
            };
        }
        int cur = 1;
        long t = Settings.System.getLong(getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 60000);
        for (int i = 0; i < vals.length; i++) if (vals[i] == t) cur = i;
        showOptions("屏幕休眠", labels, cur, runs);
    }

    void changeVolume(int dir) {
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int nv = Math.max(0, Math.min(max, cur + dir * Math.max(1, max / 15)));
        am.setStreamVolume(AudioManager.STREAM_MUSIC, nv, 0);
        rebuildContent(true);
    }

    // ===================== General =====================

    private ArrayList<Models.Group> buildGeneralGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group about = new Models.Group("关于本机");
        about.add(nav("设备名称", Build.MODEL, () -> showMessage("设备名称", Build.MODEL)));
        about.add(info("型号", Build.MODEL));
        about.add(info("系统版本", "Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）"));
        about.add(info("版本号", Build.DISPLAY));
        about.add(nav("内核版本", System.getProperty("os.version", "--"), () -> showMessage("内核版本", kernelInfo())));
        about.add(info("序列号", orDash(root("getprop ro.serialno").trim())));
        long up = SystemClock.elapsedRealtime();
        about.add(info("运行时间", formatUptime(up)));
        about.add(action("系统更新", () -> showMessage("软件更新", "当前版本\n" + Build.DISPLAY + "\n\n已是最新版本，无需更新。")));
        gs.add(about);

        Models.Group time = new Models.Group("日期与时间");
        String t24 = Settings.System.getString(getContentResolver(), Settings.System.TIME_12_24);
        boolean is24 = "24".equals(t24);
        time.add(toggle("24 小时制", is24, () -> {
            root("settings put system time_12_24 " + (is24 ? "12" : "24"));
            ui.postDelayed(() -> rebuildContent(true), 250);
        }));
        boolean auto = Settings.Global.getInt(getContentResolver(), Settings.Global.AUTO_TIME, 1) == 1;
        time.add(toggle("自动确定日期和时间", auto, () -> {
            root("settings put global auto_time " + (auto ? "0" : "1"));
            ui.postDelayed(() -> rebuildContent(true), 250);
        }));
        String tz = java.util.TimeZone.getDefault().getID();
        time.add(nav("时区", tz, this::showTimezoneOptions));
        gs.add(time);

        Models.Group lang = new Models.Group("语言与地区");
        lang.add(info("语言", "简体中文"));
        lang.add(info("地区", "中国"));
        gs.add(lang);
        return gs;
    }

    private void showTimezoneOptions() {
        final String[] ids = {"Asia/Shanghai", "Asia/Hong_Kong", "Asia/Tokyo", "UTC", "Europe/London", "America/New_York"};
        String[] labels = {"中国标准时间（北京 / 上海）", "香港", "日本（东京）", "协调世界时（UTC）", "英国（伦敦）", "美国东部（纽约）"};
        String curId = java.util.TimeZone.getDefault().getID();
        int cur = 0;
        for (int i = 0; i < ids.length; i++) if (ids[i].equals(curId)) cur = i;
        Runnable[] runs = new Runnable[ids.length];
        for (int i = 0; i < ids.length; i++) {
            final String id = ids[i];
            runs[i] = () -> {
                try {
                    AlarmManager alm = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                    if (alm != null) alm.setTimeZone(id);
                } catch (Throwable t) {
                    root("setprop persist.sys.timezone " + id);
                }
                toast("时区已设为 " + id);
                ui.postDelayed(() -> rebuildContent(true), 600);
            };
        }
        showOptions("时区", labels, cur, runs);
    }

    private String kernelInfo() {
        try {
            String out = sh("cat /proc/version");
            if (out != null && !out.trim().isEmpty()) return out.trim();
        } catch (Throwable ignore) {}
        return System.getProperty("os.version", "--");
    }

    static String formatUptime(long ms) {
        long s = ms / 1000;
        long d = s / 86400; s %= 86400;
        long h = s / 3600; s %= 3600;
        long m = s / 60;
        if (d > 0) return d + " 天 " + h + " 小时 " + m + " 分钟";
        if (h > 0) return h + " 小时 " + m + " 分钟";
        return m + " 分钟";
    }

    // ===================== Apps =====================

    private ArrayList<Models.Group> buildAppsGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group top = new Models.Group("应用管理");
        top.add(toggle("显示系统应用", showSystemApps, () -> { showSystemApps = !showSystemApps; rebuildContent(true); }));
        if (appsLoading) top.add(info("正在读取应用列表…", ""));
        else {
            int user = 0, sys = 0;
            for (AppEntry a : apps) { if (a.system) sys++; else user++; }
            top.add(info("已安装应用", "用户应用 " + user + " 个  ·  系统应用 " + sys + " 个"));
        }
        gs.add(top);

        Models.Group list = new Models.Group("已安装的应用");
        ArrayList<AppEntry> show = new ArrayList<>();
        for (AppEntry a : apps) {
            if (!showSystemApps && a.system) continue;
            if (a.pkg.equals(getPackageName())) continue;
            show.add(a);
        }
        Collections.sort(show, (a, b) -> {
            if (a.system != b.system) return a.system ? 1 : -1;
            return a.label.compareToIgnoreCase(b.label);
        });
        for (AppEntry a : show) {
            Models.Row r = new Models.Row(Models.ROW_APP);
            r.title = a.label; r.sub = a.pkg; r.tag = a; r.icon = a.icon;
            r.value = a.enabled ? formatBytes(a.size) : "已停用";
            if (!a.enabled) r.danger = true;
            list.add(r);
        }
        if (show.isEmpty() && !appsLoading) list.add(info("没有可显示的应用", ""));
        if (apps.size() > 0) {
            // avoid adding a whole extra header if list is empty
            if (!list.rows.isEmpty()) gs.add(list);
        }
        return gs;
    }

    void loadAppsIfNeeded() {
        if (appsLoaded || appsLoading) return;
        loadApps();
    }

    void loadApps() {
        appsLoading = true;
        rebuildContent(true);
        exec.execute(() -> {
            ArrayList<AppEntry> list = new ArrayList<>();
            try {
                List<ApplicationInfo> ais = pm.getInstalledApplications(PackageManager.GET_META_DATA);
                for (ApplicationInfo ai : ais) {
                    try {
                        AppEntry e = new AppEntry();
                        e.pkg = ai.packageName;
                        e.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                        e.enabled = ai.enabled;
                        CharSequence lab = ai.loadLabel(pm);
                        e.label = lab == null ? ai.packageName : lab.toString();
                        try {
                            PackageInfo pi = pm.getPackageInfo(ai.packageName, 0);
                            e.version = pi.versionName == null ? "" : pi.versionName;
                            e.size = new File(ai.sourceDir).length();
                        } catch (Throwable ignore) {}
                        try { e.hasLaunch = pm.getLaunchIntentForPackage(ai.packageName) != null; } catch (Throwable ignore) {}
                        try {
                            Drawable d = ai.loadIcon(pm);
                            if (d != null) {
                                Bitmap bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
                                Canvas c = new Canvas(bmp);
                                d.setBounds(2, 2, 94, 94);
                                d.draw(c);
                                e.icon = bmp;
                            }
                        } catch (Throwable ignore) {}
                        list.add(e);
                    } catch (Throwable ignore) {}
                }
            } catch (Throwable ignore) {}
            final ArrayList<AppEntry> fl = list;
            ui.post(() -> {
                apps.clear(); apps.addAll(fl);
                appsLoaded = true; appsLoading = false;
                if (catIdx == 5) rebuildContent(true);
                view.invalidate();
            });
        });
    }

    void showAppSheet(AppEntry a) {
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Runnable> runs = new ArrayList<>();
        if (a.hasLaunch) { labels.add("打开"); runs.add(() -> openApp(a)); }
        labels.add("强制停止"); runs.add(() -> {
            exec.execute(() -> { root("am force-stop " + a.pkg); ui.post(() -> toast("已强制停止「" + a.label + "」")); });
        });
        if (a.system) {
            labels.add(a.enabled ? "停用" : "启用");
            runs.add(() -> exec.execute(() -> {
                root(a.enabled ? "pm disable-user --user 0 " + a.pkg : "pm enable " + a.pkg);
                ui.post(() -> { toast(a.enabled ? "已停用「" + a.label + "」" : "已启用「" + a.label + "」"); loadApps(); });
            }));
        } else {
            labels.add("卸载");
            runs.add(() -> showConfirm("卸载应用", "确定要卸载「" + a.label + "」吗？", "卸载", () -> exec.execute(() -> {
                root("pm uninstall " + a.pkg);
                ui.post(() -> { toast("已卸载「" + a.label + "」"); loadApps(); });
            })));
        }
        labels.add("取消"); runs.add(null);
        showOptions(a.label + "  ·  " + a.pkg, labels.toArray(new String[0]), labels.size() - 1, runs.toArray(new Runnable[0]));
    }

    void openApp(AppEntry a) {
        try {
            Intent i = pm.getLaunchIntentForPackage(a.pkg);
            if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); }
            else toast("该应用没有可启动的界面");
        } catch (Throwable t) { toast("无法打开应用"); }
    }

    // ===================== Storage =====================

    private ArrayList<Models.Group> buildStorageGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        long total = 0, free = 0;
        try { StatFs sf = new StatFs("/data"); total = sf.getTotalBytes(); free = sf.getAvailableBytes(); } catch (Throwable ignore) {}
        long used = Math.max(0, total - free);
        Models.Group g = new Models.Group("内部存储");
        Models.Row bar = new Models.Row(Models.ROW_SLIDER);
        bar.title = "已使用 " + formatBytes(used);
        bar.progress = total > 0 ? (float) used / (float) total : 0f;
        bar.progressText = String.format(java.util.Locale.US, "%.0f%%", bar.progress * 100f);
        g.add(bar);
        g.add(info("总容量", formatBytes(total)));
        g.add(info("可用空间", formatBytes(free)));
        g.add(info("已用空间", formatBytes(used)));
        gs.add(g);
        Models.Group g2 = new Models.Group("维护");
        g2.add(action("清除应用缓存", () -> showConfirm("清除缓存", "将清理所有应用的临时缓存文件，不会删除个人数据。", "清除", () -> exec.execute(() -> {
            root("pm trim-caches 999999999999");
            ui.post(() -> { toast("缓存已清除"); rebuildContent(true); });
        }))));
        g2.add(nav("管理应用", "查看与卸载应用", () -> { sidebarFocus = 5; switchCategory(5); }));
        gs.add(g2);
        return gs;
    }

    static String formatBytes(long b) {
        if (b <= 0) return "0 B";
        double kb = b / 1024.0, mb = kb / 1024.0, gb = mb / 1024.0;
        if (gb >= 1) return String.format(java.util.Locale.US, "%.1f GB", gb);
        if (mb >= 1) return String.format(java.util.Locale.US, "%.0f MB", mb);
        if (kb >= 1) return String.format(java.util.Locale.US, "%.0f KB", kb);
        return b + " B";
    }

    // ===================== Security =====================

    private ArrayList<Models.Group> buildSecurityGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group g = new Models.Group("安全");
        boolean unknown = Settings.Secure.getInt(getContentResolver(), Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1;
        g.add(toggle("允许安装未知来源应用", unknown, () -> {
            root("settings put secure install_non_market_apps " + (unknown ? 0 : 1));
            ui.postDelayed(() -> rebuildContent(true), 250);
        }));
        g.add(info("系统权限", shRootOk() ? "特权系统应用" : "普通应用"));
        String sel = root("getenforce");
        g.add(info("SELinux", sel == null || sel.trim().isEmpty() ? "--" : ("Enforcing".equalsIgnoreCase(sel.trim()) ? "已启用（强制）" : "已关闭")));
        gs.add(g);

        Models.Group g2 = new Models.Group("调试");
        boolean adb = Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
        g2.add(info("USB 调试", adb ? "已开启" : "已关闭"));
        String port = root("getprop service.adb.tcp.port").trim();
        g2.add(info("网络 ADB", port.isEmpty() ? "未设置" : "端口 " + port));
        gs.add(g2);

        Models.Group g3 = new Models.Group("运营商定制");
        g3.add(info("运营商应用", carrierList.isEmpty() ? "无记录" : "已清理 " + carrierList.size() + " 项"));
        g3.add(action("清理运营商相关组件", () -> showConfirm("去除运营商定制", "将停用并隐藏所有运营商（CMCC）相关应用与组件，此操作可恢复。", "立即清理", () -> exec.execute(() -> {
            int n = cleanCarrierPackages();
            ui.post(() -> { toast("已清理 " + n + " 个运营商组件"); loadCarrierList(); rebuildContent(true); });
        }))));
        gs.add(g3);
        return gs;
    }

    boolean shRootOk() {
        try {
            return getPackageManager().checkSignatures(getPackageName(), "android") == PackageManager.SIGNATURE_MATCH
                    || (getApplicationInfo().flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable t) { return false; }
    }

    void loadCarrierList() {
        carrierList.clear();
        String out = sh("cat /data/local/carrier_cleanup.list 2>/dev/null");
        if (out != null) for (String l : out.split("\n")) { l = l.trim(); if (!l.isEmpty() && !l.startsWith("#")) carrierList.add(l); }
    }

    int cleanCarrierPackages() {
        int n = 0;
        for (String pkg : carrierList) {
            root("pm disable-user --user 0 " + pkg + " >/dev/null 2>&1");
            root("pm uninstall --user 0 " + pkg + " >/dev/null 2>&1");
            n++;
        }
        // also generic CMCC prefixes if present
        String out = sh("pm list packages 2>/dev/null");
        if (out != null) {
            for (String l : out.split("\n")) {
                l = l.trim();
                if (!l.startsWith("package:")) continue;
                String pkg = l.substring(8);
                String low = pkg.toLowerCase();
                if (low.contains("cmcc") || low.contains("chinamobile") || low.contains("migu") || low.contains("cmmobi") || low.contains(".andlink") || low.contains("mstarsms")) {
                    root("pm disable-user --user 0 " + pkg + " >/dev/null 2>&1");
                    root("pm uninstall --user 0 " + pkg + " >/dev/null 2>&1");
                    n++;
                }
            }
        }
        return n;
    }

    // ===================== System =====================

    private ArrayList<Models.Group> buildSystemGroups() {
        ArrayList<Models.Group> gs = new ArrayList<>();
        Models.Group g = new Models.Group("电源");
        g.add(action("休眠", () -> {
            try {
                PowerManager pmg = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pmg != null) invoke(pmg, "goToSleep", SystemClock.uptimeMillis());
                toast("设备即将进入休眠");
            } catch (Throwable t) { toast("休眠失败：" + t.getMessage()); }
        }));
        g.add(action("重启设备", () -> showConfirm("重启设备", "确定要重启电视盒子吗？", "重启", () -> exec.execute(() -> {
            try {
                PowerManager pmg = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pmg != null) pmg.reboot(null);
            } catch (Throwable t) {
                root("reboot");
            }
        }))));
        g.add(action("关机", () -> showConfirm("关机", "确定要关闭电视盒子吗？", "关机", () -> exec.execute(() -> {
            try {
                PowerManager pmg = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pmg != null) pmg.reboot("shutdown");
            } catch (Throwable t) {
                root("reboot -p");
            }
        }))));
        gs.add(g);

        Models.Group g2 = new Models.Group("系统信息");
        g2.add(info("型号", Build.MODEL));
        g2.add(info("版本号", Build.DISPLAY));
        g2.add(nav("关于本机", "查看全部信息", () -> { sidebarFocus = 4; switchCategory(4); }));
        gs.add(g2);

        Models.Group g3 = new Models.Group("快捷操作");
        g3.add(action("返回桌面", () -> root("input keyevent 3")));
        g3.add(action("截取当前屏幕", () -> exec.execute(() -> {
            String p = "/sdcard/Pictures/screenshot_" + System.currentTimeMillis() + ".png";
            root("mkdir -p /sdcard/Pictures; screencap -p " + p);
            ui.post(() -> toast("截图已保存到 " + p));
        })));
        gs.add(g3);
        return gs;
    }

    // ===================== overlay helpers =====================

    void showConfirm(String title, String msg, String okLabel, Runnable onOk) {
        showConfirm(title, msg, okLabel, onOk, 1);
    }

    /** defaultFocus: 0 = 取消 (safe default), 1 = 确认 */
    void showConfirm(String title, String msg, String okLabel, Runnable onOk, int defaultFocus) {
        overlay = OV_CONFIRM; ovTitle = title; ovMessage = msg; ovFocus = defaultFocus; ovOnConfirm = onOk;
        view.onOverlayChanged();
        view.invalidate();
    }

    void showMessage(String title, String msg) {
        overlay = OV_MESSAGE; ovTitle = title; ovMessage = msg;
        view.onOverlayChanged();
        view.invalidate();
    }

    void showOptions(String title, String[] options, int selected, Runnable[] actions) {
        overlay = OV_OPTIONS; ovTitle = title; ovOptions = options; ovActions = actions; ovFocus = Math.max(0, selected);
        view.onOverlayChanged();
        view.invalidate();
    }

    void showKeyboard(String ssid) {
        overlay = OV_KEYBOARD; kbSsid = ssid; kbSecure = true;
        kbText.setLength(0); kbShift = false; kbSymbols = false;
        ovTitle = "输入「" + ssid + "」的密码";
        view.onOverlayChanged();
        view.invalidate();
    }

    void closeOverlay() {
        overlay = OV_NONE; ovOptions = null; ovActions = null; ovOnConfirm = null;
        view.onOverlayChanged();
        view.invalidate();
    }

    void kbPress(SettingsView.KeyItem k) {
        if (k == null) return;
        switch (k.kind) {
            case 1: kbShift = !kbShift; view.onKeyboardPageChanged(); break;
            case 2: kbSymbols = !kbSymbols; kbShift = false; view.onKeyboardPageChanged(); break;
            case 3: kbText.append(' '); break;
            case 4: if (kbText.length() > 0) kbText.deleteCharAt(kbText.length() - 1); break;
            case 5: closeOverlay(); break;
            case 6: {
                String ssid = kbSsid, pass = kbText.toString();
                closeOverlay();
                connectWifiNow(ssid, pass, true);
                break;
            }
            default: if (k.text != null) kbText.append(k.text); break;
        }
        view.invalidate();
    }

    void toast(String msg) {
        toastText = msg == null ? "" : msg;
        toastUntil = System.currentTimeMillis() + 2600;
        view.invalidate();
    }

    // ===================== shell utils =====================

    static String ssh(String s) {
        if (s == null) return "";
        return s.replace("'", "'\\''");
    }

    String sh(String cmd) {
        return execCmd(new String[]{"/system/bin/sh", "-c", cmd});
    }

    String root(String cmd) {
        // Privileged system app: shell commands run under our uid with granted system permissions.
        String out = execCmd(new String[]{"/system/bin/sh", "-c", cmd});
        return out == null ? "" : out;
    }

    private String execCmd(String[] argv) {
        Process p = null;
        try {
            p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) { sb.append(line).append('\n'); }
            br.close();
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignore) {}
        }
    }

    static Object invoke(Object target, String name, Object... args) throws Exception {
        if (target == null) throw new NullPointerException("target null");
        for (Method m : target.getClass().getMethods()) {
            if (!m.getName().equals(name)) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != args.length) continue;
            boolean ok = true;
            for (int i = 0; i < pt.length; i++) {
                if (args[i] == null) { if (pt[i].isPrimitive()) { ok = false; break; } }
                else if (!wrap(pt[i]).isInstance(args[i])) { ok = false; break; }
            }
            if (!ok) continue;
            m.setAccessible(true);
            return m.invoke(target, args);
        }
        throw new NoSuchMethodException(name);
    }

    private static Class<?> wrap(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == int.class) return Integer.class;
        if (c == boolean.class) return Boolean.class;
        if (c == long.class) return Long.class;
        if (c == float.class) return Float.class;
        if (c == double.class) return Double.class;
        if (c == short.class) return Short.class;
        if (c == byte.class) return Byte.class;
        if (c == char.class) return Character.class;
        return c;
    }
}
