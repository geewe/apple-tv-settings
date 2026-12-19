package com.tvbox.appletvsettings;

import android.graphics.Bitmap;

import java.util.ArrayList;

final class Models {
    static final int ROW_NAV = 0;
    static final int ROW_TOGGLE = 1;
    static final int ROW_INFO = 2;
    static final int ROW_ACTION = 3;
    static final int ROW_SLIDER = 4;
    static final int ROW_WIFI = 5;
    static final int ROW_APP = 6;

    static final int ICON_WIFI = 0;
    static final int ICON_BT = 1;
    static final int ICON_DISPLAY = 2;
    static final int ICON_GENERAL = 3;
    static final int ICON_APPS = 4;
    static final int ICON_STORAGE = 5;
    static final int ICON_SECURITY = 6;
    static final int ICON_SYSTEM = 7;
    static final int ICON_CAST = 8;

    static final class Category {
        String id, title, subtitle;
        int icon;
        int color1, color2;
        Category(String id, String title, String subtitle, int icon, int c1, int c2) {
            this.id = id; this.title = title; this.subtitle = subtitle;
            this.icon = icon; this.color1 = c1; this.color2 = c2;
        }
    }

    static final class Row {
        int type;
        String title, value, sub;
        boolean toggle, danger, hasChevron, checked;
        Runnable onClick, onToggle, onLeft, onRight;
        Bitmap icon;
        Object tag;
        float progress;
        String progressText;
        Row(int type) { this.type = type; }
    }

    static final class Group {
        String header;
        ArrayList<Row> rows = new ArrayList<>();
        Group(String header) { this.header = header; }
        Row add(Row r) { rows.add(r); return r; }
    }

    static class WifiEntry {
        String ssid, bssid;
        int level, freq;
        boolean secured, connected;
    }

    static class AppEntry {
        String pkg, label, version;
        boolean system, enabled, hasLaunch;
        long size;
        Bitmap icon;
    }
}
