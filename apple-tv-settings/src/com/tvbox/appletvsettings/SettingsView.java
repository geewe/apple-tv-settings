package com.tvbox.appletvsettings;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.view.KeyEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

public class SettingsView extends View {

    final MainActivity act;
    float W = 1920, H = 1080, sc = 1f;
    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Path path = new Path();
    final RectF r = new RectF();
    final RectF r2 = new RectF();

    Typeface tfRegular, tfMedium, tfBold, tfLight;

    // metrics
    float padX, sidebarX, sidebarW, contentX, contentW, panelY, panelH, panelR, panelB;
    float contentTop, contentAreaH, panelPadX;
    float rowPad, rowChevronW, toggleW, toggleH;
    float groupL, groupR;

    static final class RowLayout {
        int flatIndex;
        Models.Row row;
        float top, bottom, height;
        int groupIndex;
    }
    final ArrayList<RowLayout> layouts = new ArrayList<>();
    float totalContentH = 0f, maxScroll = 0f;
    float scrollTargetLocal = 0f;

    // keyboard
    static final class KeyItem {
        String label;
        String text;
        int kind; // 0 char, 1 shift, 2 toggle symbols, 3 space, 4 del, 5 cancel, 6 connect, 7 toggle letters
        RectF rect = new RectF();
    }
    final ArrayList<KeyItem> kbKeys = new ArrayList<>();
    int kbFocus = 0;
    RectF kbCard = new RectF();
    float kbFieldBottom = 0f;

    boolean kbDirty = true;
    float spinnerAngle = 0f;

    public SettingsView(MainActivity activity) {
        super(activity);
        this.act = activity;
        setFocusable(true);
        setFocusableInTouchMode(true);
        tfRegular = Typeface.create("sans-serif", Typeface.NORMAL);
        tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        tfBold = Typeface.create("sans-serif", Typeface.BOLD);
        tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL);
    }

    // ===================== metrics / layout =====================

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        W = w; H = h;
        sc = Math.min(W / 1920f, H / 1080f);
        if (sc <= 0) sc = 1f;
        padX = W * 0.045f;
        sidebarX = padX;
        sidebarW = W * 0.285f;
        contentX = padX + sidebarW + W * 0.028f;
        contentW = W - contentX - padX;
        panelY = H * 0.07f;
        panelH = H * 0.86f;
        panelR = contentX + contentW;
        panelB = panelY + panelH;
        contentTop = panelY + 184f * sc;
        contentAreaH = panelB - contentTop - 34f * sc;
        panelPadX = 44f * sc;
        rowPad = 40f * sc;
        rowChevronW = 34f * sc;
        toggleW = 92f * sc;
        toggleH = 52f * sc;
        groupL = contentX + panelPadX;
        groupR = panelR - panelPadX;
        kbDirty = true;
        layoutContent();
    }

    float rowHeight(Models.Row row) {
        if (row.type == Models.ROW_SLIDER) return 120f * sc;
        if (row.type == Models.ROW_APP) return 106f * sc;
        return 94f * sc;
    }

    void layoutContent() {
        layouts.clear();
        if (act.groups == null) { totalContentH = 0; maxScroll = 0; return; }
        float y = 0f;
        float headerH = 52f * sc;
        float groupGap = 34f * sc;
        int flat = 0;
        for (int gi = 0; gi < act.groups.size(); gi++) {
            Models.Group g = act.groups.get(gi);
            y += headerH;
            for (Models.Row row : g.rows) {
                RowLayout rl = new RowLayout();
                rl.row = row; rl.flatIndex = flat++; rl.groupIndex = gi;
                rl.top = y; rl.height = rowHeight(row); rl.bottom = y + rl.height;
                layouts.add(rl);
                y += rl.height;
            }
            y += groupGap;
        }
        // trailing spacing for last group
        totalContentH = Math.max(0, y - groupGap + 10f * sc);
        maxScroll = Math.max(0f, totalContentH - contentAreaH + 8f * sc);
        if (act.scrollTarget > maxScroll) act.scrollTarget = maxScroll;
        if (act.scrollTarget < 0) act.scrollTarget = 0f;
        if (act.scrollCur > maxScroll) act.scrollCur = maxScroll;
    }

    void onContentChanged(boolean keepFocus) {
        layoutContent();
        if (!keepFocus) {
            act.scrollCur = 0f;
            act.scrollTarget = 0f;
            act.contentPos = act.contentFocus;
        }
        ensureVisible(act.contentFocus);
        invalidate();
    }

    void onCategoryChanged() {
        layoutContent();
        act.scrollCur = 0f; act.scrollTarget = 0f;
        act.contentPos = act.contentFocus;
        ensureVisible(act.contentFocus);
        invalidate();
    }

    void ensureVisible(int idx) {
        if (idx < 0 || idx >= layouts.size()) return;
        RowLayout rl = layouts.get(idx);
        float margin = 30f * sc;
        if (rl.top < act.scrollTarget + margin) act.scrollTarget = rl.top - margin;
        else if (rl.bottom > act.scrollTarget + contentAreaH - margin) act.scrollTarget = rl.bottom - contentAreaH + margin;
        if (act.scrollTarget < 0) act.scrollTarget = 0f;
        if (act.scrollTarget > maxScroll) act.scrollTarget = maxScroll;
        invalidate();
    }

    void animateSpin() {
        act.wifiScanning = true;
        invalidate();
    }

    void onOverlayChanged() {
        kbDirty = true;
        if (act.overlay == MainActivity.OV_KEYBOARD) buildKeyboard();
        invalidate();
    }

    void onKeyboardPageChanged() {
        buildKeyboard();
        invalidate();
    }

    // ===================== drawing entry =====================

    static float approach(float cur, float target, float f) {
        float d = target - cur;
        if (Math.abs(d) < 0.004f) return target;
        return cur + d * f;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        boolean needMore = false;
        if (W <= 0 || H <= 0) return;

        float dSide = act.sidebarFocus - act.sidebarPos;
        if (Math.abs(dSide) > 0.002f) { act.sidebarPos = approach(act.sidebarPos, act.sidebarFocus, 0.30f); needMore = true; }
        else act.sidebarPos = act.sidebarFocus;

        float dCon = act.contentFocus - act.contentPos;
        if (Math.abs(dCon) > 0.002f) { act.contentPos = approach(act.contentPos, act.contentFocus, 0.32f); needMore = true; }
        else act.contentPos = act.contentFocus;

        float dScr = act.scrollTarget - act.scrollCur;
        if (Math.abs(dScr) > 0.6f) { act.scrollCur = approach(act.scrollCur, act.scrollTarget, 0.26f); needMore = true; }
        else act.scrollCur = act.scrollTarget;

        if (act.wifiScanning) {
            spinnerAngle += 9f;
            if (spinnerAngle > 360f) spinnerAngle -= 360f;
            needMore = true;
        }
        long now = System.currentTimeMillis();
        if (now < act.toastUntil) needMore = true;
        if (act.overlay != MainActivity.OV_NONE) needMore = false;

        drawBackground(canvas);
        drawSidebar(canvas);
        drawContent(canvas);
        drawToast(canvas, now);
        if (act.overlay != MainActivity.OV_NONE) drawOverlay(canvas);

        if (needMore) postInvalidateOnAnimation();
    }

    // ===================== background =====================

    void drawBackground(Canvas c) {
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255);
        p.setLetterSpacing(0f);
        p.setShader(new LinearGradient(0, 0, W, H, new int[]{0xFF06080E, 0xFF0E1320, 0xFF0A0D16}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(null);

        // soft glow blobs
        p.setShader(new RadialGradient(W * 0.86f, H * 0.05f, W * 0.55f,
                new int[]{0x4D2563EB, 0x222563EB, 0x002563EB}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(new RadialGradient(W * 0.05f, H * 1.0f, W * 0.55f,
                new int[]{0x407C3AED, 0x1A7C3AED, 0x007C3AED}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(new RadialGradient(W * 0.55f, H * 0.95f, W * 0.42f,
                new int[]{0x2638BDF8, 0x0D38BDF8, 0x0038BDF8}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(null);
    }

    // ===================== sidebar =====================

    void drawText(Canvas c, String s, float x, float y, float size, int color, Typeface tf, Paint.Align align) {
        tp.setShader(null);
        tp.setTypeface(tf);
        tp.setTextSize(size);
        tp.setColor(color);
        tp.setTextAlign(align);
        tp.setLetterSpacing(0f);
        c.drawText(s, x, y, tp);
    }

    static int lerpColor(int a, int b, float t) {
        if (t < 0) t = 0; if (t > 1) t = 1;
        int aa = (int) ((a >> 24 & 0xff) + ((b >> 24 & 0xff) - (a >> 24 & 0xff)) * t);
        int ar = (int) ((a >> 16 & 0xff) + ((b >> 16 & 0xff) - (a >> 16 & 0xff)) * t);
        int ag = (int) ((a >> 8 & 0xff) + ((b >> 8 & 0xff) - (a >> 8 & 0xff)) * t);
        int ab = (int) ((a & 0xff) + ((b & 0xff) - (a & 0xff)) * t);
        return (aa << 24) | (ar << 16) | (ag << 8) | ab;
    }

    void drawSidebar(Canvas c) {
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255);
        // heading
        tp.setTypeface(tfBold);
        tp.setTextSize(66f * sc);
        tp.setColor(0xFFFFFFFF);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setLetterSpacing(-0.01f);
        c.drawText("设置", sidebarX + 6f * sc, H * 0.125f, tp);
        tp.setLetterSpacing(0f);
        tp.setTypeface(tfRegular);
        tp.setTextSize(25f * sc);
        tp.setColor(0x66FFFFFF);
        c.drawText("系统设置", sidebarX + 8f * sc, H * 0.125f + 40f * sc, tp);

        float itemH = H * 0.0655f;
        float itemGap = H * 0.0072f;
        float startY = H * 0.19f;
        int n = act.cats.size();
        for (int i = 0; i < n; i++) {
            Models.Category cat = act.cats.get(i);
            float y = startY + i * (itemH + itemGap);
            float a = Math.max(0f, 1f - Math.abs(act.sidebarPos - i));
            boolean active = act.focusArea == MainActivity.AREA_SIDEBAR;
            float hl = active ? a : 0f;

            if (hl > 0.01f) {
                r.set(sidebarX - 18f * sc, y, sidebarX + sidebarW - 4f * sc, y + itemH);
                p.setShader(null);
                p.setColor((int) (0.14f * 255f * hl) << 24 | 0xFFFFFF);
                c.drawRoundRect(r, 26f * sc, 26f * sc, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2f * sc);
                p.setColor((int) (0.16f * 255f * hl) << 24 | 0xFFFFFF);
                c.drawRoundRect(r, 26f * sc, 26f * sc, p);
                p.setStyle(Paint.Style.FILL);
            }

            // icon tile
            float iconSize = 50f * sc;
            float ix = sidebarX + 10f * sc;
            float iy = y + (itemH - iconSize) / 2f;
            r2.set(ix, iy, ix + iconSize, iy + iconSize);
            p.setAlpha(255);
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(ix, iy, ix + iconSize, iy + iconSize, cat.color1, cat.color2, Shader.TileMode.CLAMP));
            c.drawRoundRect(r2, 16f * sc, 16f * sc, p);
            p.setShader(null);
            drawCategoryIcon(c, cat.icon, ix + iconSize / 2f, iy + iconSize / 2f, iconSize * 0.54f, 0xFFFFFFFF, 1f);

            // title
            int col = lerpColor(0xFFA7AEBD, 0xFFFFFFFF, hl);
            tp.setTypeface(hl > 0.5f ? tfBold : tfMedium);
            tp.setTextSize(36f * sc);
            tp.setColor(col);
            tp.setTextAlign(Paint.Align.LEFT);
            tp.setLetterSpacing(0f);
            float ty = y + itemH / 2f + 13f * sc;
            c.drawText(cat.title, ix + iconSize + 22f * sc, ty, tp);
        }
    }

    // ===================== content =====================

    void drawContent(Canvas c) {
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255);
        // panel glass
        r.set(contentX, panelY, panelR, panelB);
        p.setShader(new LinearGradient(contentX, panelY, contentX, panelB,
                new int[]{0xD9202533, 0xCC161A25}, null, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, 40f * sc, 40f * sc, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f * sc);
        p.setColor(0x22FFFFFF);
        c.drawRoundRect(r, 40f * sc, 40f * sc, p);
        p.setStyle(Paint.Style.FILL);
        // top highlight line
        p.setColor(0x10FFFFFF);
        r2.set(contentX + 40f * sc, panelY + 4f * sc, panelR - 40f * sc, panelY + 6f * sc);
        c.drawRoundRect(r2, 2f * sc, 2f * sc, p);

        if (act.catIdx < 0 || act.catIdx >= act.cats.size()) return;
        Models.Category cat = act.cats.get(act.catIdx);
        tp.setTypeface(tfBold);
        tp.setTextSize(58f * sc);
        tp.setColor(0xFFFFFFFF);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setLetterSpacing(-0.01f);
        c.drawText(cat.title, contentX + 52f * sc, panelY + 92f * sc, tp);
        tp.setLetterSpacing(0f);
        tp.setTypeface(tfRegular);
        tp.setTextSize(27f * sc);
        tp.setColor(0xFF9AA3B5);
        c.drawText(cat.subtitle, contentX + 54f * sc, panelY + 136f * sc, tp);

        // clip content region
        c.save();
        c.clipRect(contentX + 20f * sc, contentTop - 16f * sc, panelR - 20f * sc, panelB - 18f * sc);

        int flat = 0;
        float headerH = 52f * sc;
        float groupGap = 34f * sc;
        // group cards first
        float y = 0f;
        for (int gi = 0; gi < act.groups.size(); gi++) {
            Models.Group g = act.groups.get(gi);
            y += headerH;
            float gTop = y;
            for (Models.Row row : g.rows) y += rowHeight(row);
            float gBottom = y;
            float sy = contentTop + gTop - act.scrollCur;
            float eh = gBottom - gTop;
            if (sy + eh >= contentTop - 30 * sc && sy <= panelB) {
                // header
                if (g.header != null && !g.header.isEmpty()) {
                    tp.setTypeface(tfBold);
                    tp.setTextSize(25f * sc);
                    tp.setColor(0xFF8B94A8);
                    tp.setTextAlign(Paint.Align.LEFT);
                    tp.setLetterSpacing(0.06f);
                    c.drawText(g.header, groupL + 8f * sc, sy - 18f * sc, tp);
                    tp.setLetterSpacing(0f);
                }
                r.set(groupL, sy, groupR, sy + eh);
                p.setShader(null);
                p.setColor(0xFF1D2231);
                c.drawRoundRect(r, 28f * sc, 28f * sc, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1.5f * sc);
                p.setColor(0x14FFFFFF);
                c.drawRoundRect(r, 28f * sc, 28f * sc, p);
                p.setStyle(Paint.Style.FILL);
            }
            y += groupGap;
        }

        // rows
        for (RowLayout rl : layouts) {
            Models.Row row = rl.row;
            float sy = contentTop + rl.top - act.scrollCur;
            float h = rl.height;
            if (sy + h < contentTop - 20f * sc || sy > panelB - 10f * sc) continue;
            float hl = 0f;
            if (act.focusArea == MainActivity.AREA_CONTENT) {
                hl = Math.max(0f, 1f - Math.abs(act.contentPos - rl.flatIndex));
            }
            drawRow(c, row, rl, sy, h, hl);

            // divider
            int gi = rl.groupIndex;
            if (gi < act.groups.size()) {
                Models.Group g = act.groups.get(gi);
                boolean last = g.rows.get(g.rows.size() - 1) == row;
                if (!last) {
                    p.setColor(0x14FFFFFF);
                    c.drawRect(groupL + 40f * sc, sy + h - 1f * sc, groupR - 40f * sc, sy + h + 1f * sc, p);
                }
            }
        }

        if (act.wifiScanning) {
            // small spinner in bottom-right of panel
            float cx = panelR - 68f * sc, cy = panelB - 58f * sc, rad = 17f * sc;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4f * sc);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(0x22FFFFFF);
            c.drawCircle(cx, cy, rad, p);
            p.setColor(0xFF60A5FA);
            r.set(cx - rad, cy - rad, cx + rad, cy + rad);
            c.drawArc(r, spinnerAngle, 110f, false, p);
            p.setStyle(Paint.Style.FILL);
            p.setStrokeCap(Paint.Cap.BUTT);
        }
        c.restore();
    }

    void drawRow(Canvas c, Models.Row row, RowLayout rl, float sy, float h, float hl) {
        float xL = groupL + rowPad;
        float xR = groupR - rowPad;
        float cy = sy + h / 2f;

        if (hl > 0.01f) {
            r.set(groupL + 6f * sc, sy + 4f * sc, groupR - 6f * sc, sy + h - 4f * sc);
            p.setShader(null);
            p.setColor(((int) (0.15f * 255f * hl) << 24) | 0xFFFFFF);
            c.drawRoundRect(r, 22f * sc, 22f * sc, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2f * sc);
            p.setColor(((int) (0.26f * 255f * hl) << 24) | 0xFFFFFF);
            c.drawRoundRect(r, 22f * sc, 22f * sc, p);
            p.setStyle(Paint.Style.FILL);
        }

        int titleCol = lerpColor(0xFFD3D8E3, 0xFFFFFFFF, hl);
        int valueCol = lerpColor(0xFF8C95A8, 0xFFD5DAE5, hl);
        tp.setLetterSpacing(0f);
        tp.setTextAlign(Paint.Align.LEFT);

        if (row.type == Models.ROW_SLIDER) {
            tp.setTypeface(tfMedium);
            tp.setTextSize(34f * sc);
            tp.setColor(titleCol);
            tp.setTextAlign(Paint.Align.LEFT);
            float ty = sy + 46f * sc + 12f * sc;
            c.drawText(row.title == null ? "" : row.title, xL, ty, tp);
            if (row.progressText != null) {
                tp.setTypeface(tfRegular);
                tp.setTextSize(30f * sc);
                tp.setColor(valueCol);
                tp.setTextAlign(Paint.Align.RIGHT);
                c.drawText(row.progressText, xR, ty, tp);
                tp.setTextAlign(Paint.Align.LEFT);
            }
            float barY = sy + h - 42f * sc;
            r.set(xL, barY, xR, barY + 12f * sc);
            p.setShader(null);
            p.setColor(0x26FFFFFF);
            c.drawRoundRect(r, 6f * sc, 6f * sc, p);
            float prog = Math.max(0f, Math.min(1f, row.progress));
            if (prog > 0.005f) {
                r2.set(xL, barY, xL + Math.max(12f * sc, (xR - xL) * prog), barY + 12f * sc);
                p.setShader(new LinearGradient(xL, 0, xR, 0, 0xFF60A5FA, 0xFF3B82F6, Shader.TileMode.CLAMP));
                c.drawRoundRect(r2, 6f * sc, 6f * sc, p);
                p.setShader(null);
            }
            if (row.onLeft != null) {
                float kx = xL + (xR - xL) * prog;
                p.setColor(0xFFFFFFFF);
                c.drawCircle(Math.min(xR, Math.max(xL, kx)), barY + 6f * sc, (hl > 0.5f ? 15f : 12f) * sc, p);
            }
            return;
        }

        if (row.type == Models.ROW_APP) {
            float iconS = 56f * sc;
            float ix = xL;
            float iy = sy + (h - iconS) / 2f;
            if (row.icon != null) {
                r.set(ix, iy, ix + iconS, iy + iconS);
                c.save();
                c.clipPath(roundRectPath(r, 14f * sc));
                c.drawBitmap(row.icon, null, r, p);
                c.restore();
            } else {
                r.set(ix, iy, ix + iconS, iy + iconS);
                p.setShader(new LinearGradient(ix, iy, ix + iconS, iy + iconS, 0xFF3B82F6, 0xFF1D4ED8, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, 14f * sc, 14f * sc, p);
                p.setShader(null);
            }
            tp.setTypeface(tfMedium);
            tp.setTextSize(34f * sc);
            tp.setColor(titleCol);
            tp.setTextAlign(Paint.Align.LEFT);
            c.drawText(clip(row.title, xR - (xL + iconS + 22f * sc) - 190f * sc, 34f * sc, tfMedium), xL + iconS + 22f * sc, sy + 48f * sc + 12f * sc, tp);
            if (row.sub != null) {
                tp.setTypeface(tfRegular);
                tp.setTextSize(22f * sc);
                tp.setColor(0xFF7E8799);
                c.drawText(clip(row.sub, xR - (xL + iconS + 22f * sc) - 160f * sc, 22f * sc, tfRegular), xL + iconS + 22f * sc, sy + 78f * sc + 8f * sc, tp);
            }
            if (row.value != null) {
                tp.setTypeface(tfRegular);
                tp.setTextSize(28f * sc);
                tp.setColor(row.danger ? 0xFFF87171 : valueCol);
                tp.setTextAlign(Paint.Align.RIGHT);
                c.drawText(row.value, xR, cy + 10f * sc, tp);
                tp.setTextAlign(Paint.Align.LEFT);
            }
            return;
        }

        if (row.type == Models.ROW_WIFI) {
            tp.setTypeface(hl > 0.5f ? tfBold : tfMedium);
            tp.setTextSize(35f * sc);
            tp.setColor(hl > 0.5f ? 0xFFFFFFFF : 0xFFE6E9F0);
            tp.setTextAlign(Paint.Align.LEFT);
            c.drawText(clip(row.title == null ? "" : row.title, (xR - xL) - 260f * sc, 35f * sc, tfMedium), xL, cy + 12f * sc, tp);
            float rx = xR;
            // lock icon
            if (row.toggle) {
                rx -= drawLockIcon(c, rx, cy, 22f * sc, 0xFF9AA3B5);
                rx -= 18f * sc;
            }
            // signal bars
            int bars = 1;
            if ("强".equals(row.sub)) bars = 4; else if ("中".equals(row.sub)) bars = 3; else bars = 2;
            for (int i = 0; i < 4; i++) {
                float bh = (8f + i * 5f) * sc;
                float bx = rx - (4 - i) * 11f * sc;
                p.setShader(null);
                p.setColor(i < bars ? (row.checked ? 0xFF34D399 : 0xFFD0D5DF) : 0x33FFFFFF);
                r.set(bx, cy + 10f * sc - bh, bx + 6f * sc, cy + 10f * sc);
                c.drawRoundRect(r, 2f * sc, 2f * sc, p);
            }
            if (row.checked) {
                tp.setTypeface(tfMedium);
                tp.setTextSize(26f * sc);
                tp.setColor(0xFF34D399);
                tp.setTextAlign(Paint.Align.RIGHT);
                c.drawText("已连接", rx - 58f * sc, cy + 10f * sc, tp);
                tp.setTextAlign(Paint.Align.LEFT);
            }
            return;
        }

        // standard text rows
        tp.setTypeface(row.type == Models.ROW_INFO ? tfRegular : tfMedium);
        tp.setTextSize(35f * sc);
        if (row.type == Models.ROW_ACTION && row.danger) tp.setColor(0xFFFF6B6B);
        else tp.setColor(titleCol);
        tp.setTextAlign(Paint.Align.LEFT);
        float reserve = 0f;
        if (row.type == Models.ROW_TOGGLE) reserve = toggleW + 30f * sc;
        else if (row.hasChevron) reserve = rowChevronW + 20f * sc;
        String title = row.title == null ? "" : row.title;
        c.drawText(clip(title, Math.max(120f * sc, (xR - xL) - reserve - (row.value != null && !row.value.isEmpty() ? 360f * sc : 0f)), 35f * sc, tfMedium), xL, cy + 12f * sc, tp);

        if (row.type == Models.ROW_TOGGLE) {
            boolean on = row.toggle;
            float tx1 = xR;
            float tx0 = xR - toggleW;
            float ty0 = cy - toggleH / 2f;
            r.set(tx0, ty0, tx1, ty0 + toggleH);
            p.setShader(null);
            p.setColor(on ? 0xFF30D158 : 0xFF454C5C);
            c.drawRoundRect(r, toggleH / 2f, toggleH / 2f, p);
            float knobR = toggleH / 2f - 5f * sc;
            float kx = on ? tx1 - toggleH / 2f : tx0 + toggleH / 2f;
            p.setColor(0x33000000);
            c.drawCircle(kx, cy + 2f * sc, knobR, p);
            p.setColor(0xFFFFFFFF);
            c.drawCircle(kx, cy, knobR, p);
            return;
        }

        if (row.hasChevron) {
            float cxp = xR - rowChevronW * 0.5f - 2f * sc;
            path.reset();
            path.moveTo(cxp - 7f * sc, cy - 13f * sc);
            path.lineTo(cxp + 7f * sc, cy);
            path.lineTo(cxp - 7f * sc, cy + 13f * sc);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4f * sc);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(lerpColor(0xFF5F687B, 0xFFAEB7C9, hl));
            c.drawPath(path, p);
            p.setStyle(Paint.Style.FILL);
        }

        if (row.value != null && !row.value.isEmpty()) {
            tp.setTypeface(tfRegular);
            tp.setTextSize(30f * sc);
            tp.setColor(valueCol);
            tp.setTextAlign(Paint.Align.RIGHT);
            float vx = xR - reserve;
            c.drawText(clip(row.value, (xR - xL) * 0.52f, 30f * sc, tfRegular), vx, cy + 10f * sc, tp);
            tp.setTextAlign(Paint.Align.LEFT);
        }
    }

    String clip(String s, float maxW, float size, Typeface tf) {
        if (s == null) return "";
        tp.setTypeface(tf);
        tp.setTextSize(size);
        if (tp.measureText(s) <= maxW) return s;
        String suf = "…";
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi) / 2;
            if (tp.measureText(s.substring(0, mid) + suf) <= maxW) lo = mid + 1; else hi = mid;
        }
        int cut = Math.max(0, lo - 1);
        return s.substring(0, cut) + suf;
    }

    Path roundRectPath(RectF rect, float rad) {
        Path pa = new Path();
        pa.addRoundRect(rect, rad, rad, Path.Direction.CW);
        return pa;
    }

    float drawLockIcon(Canvas c, float rightX, float centerY, float size, int color) {
        float w = size * 0.78f, h = size * 0.6f;
        float x0 = rightX - size, y0 = centerY - size * 0.28f;
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.6f * sc);
        p.setColor(color);
        r.set(x0 + size * 0.22f, centerY - size * 0.55f, x0 + size * 0.78f, centerY + size * 0.05f);
        c.drawArc(r, 180f, 180f, false, p);
        p.setStyle(Paint.Style.FILL);
        r.set(x0 + size * 0.12f, centerY - size * 0.12f, x0 + size * 0.88f, centerY + size * 0.36f);
        c.drawRoundRect(r, 3f * sc, 3f * sc, p);
        return size;
    }

    // ===================== category icons =====================

    void drawCategoryIcon(Canvas c, int icon, float cx, float cy, float s, int color, float alpha) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        p.setAlpha((int) (255 * alpha));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        switch (icon) {
            case Models.ICON_WIFI: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.15f);
                for (int k = 0; k < 3; k++) {
                    float rad = s * (0.32f + k * 0.26f);
                    r.set(cx - rad, cy - rad + s * 0.16f, cx + rad, cy + rad + s * 0.16f);
                    c.drawArc(r, 225f, 90f, false, p);
                }
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy + s * 0.30f, s * 0.11f, p);
                break;
            }
            case Models.ICON_BT: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.14f);
                path.reset();
                path.moveTo(cx - s * 0.10f, cy - s * 0.50f);
                path.lineTo(cx + s * 0.28f, cy - s * 0.18f);
                path.lineTo(cx - s * 0.24f, cy + s * 0.22f);
                path.moveTo(cx - s * 0.10f, cy + s * 0.50f);
                path.lineTo(cx + s * 0.28f, cy + s * 0.18f);
                path.lineTo(cx - s * 0.24f, cy - s * 0.22f);
                c.drawPath(path, p);
                break;
            }
            case Models.ICON_DISPLAY: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.14f);
                r.set(cx - s * 0.52f, cy - s * 0.42f, cx + s * 0.52f, cy + s * 0.26f);
                c.drawRoundRect(r, s * 0.10f, s * 0.10f, p);
                path.reset();
                path.moveTo(cx, cy + s * 0.26f); path.lineTo(cx, cy + s * 0.44f);
                path.moveTo(cx - s * 0.26f, cy + s * 0.46f); path.lineTo(cx + s * 0.26f, cy + s * 0.46f);
                c.drawPath(path, p);
                break;
            }
            case Models.ICON_GENERAL: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.16f);
                c.drawCircle(cx, cy, s * 0.26f, p);
                p.setStrokeWidth(s * 0.16f);
                for (int i = 0; i < 8; i++) {
                    double ang = Math.toRadians(i * 45);
                    float x0 = cx + (float) Math.cos(ang) * s * 0.38f;
                    float y0 = cy + (float) Math.sin(ang) * s * 0.38f;
                    float x1 = cx + (float) Math.cos(ang) * s * 0.52f;
                    float y1 = cy + (float) Math.sin(ang) * s * 0.52f;
                    c.drawLine(x0, y0, x1, y1, p);
                }
                break;
            }
            case Models.ICON_APPS: {
                float sz = s * 0.36f, gap = s * 0.12f;
                for (int i = 0; i < 4; i++) {
                    float x = cx - sz - gap / 2f + (i % 2) * (sz + gap);
                    float y = cy - sz - gap / 2f + (i / 2) * (sz + gap);
                    r.set(x, y, x + sz, y + sz);
                    c.drawRoundRect(r, s * 0.09f, s * 0.09f, p);
                }
                break;
            }
            case Models.ICON_STORAGE: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.14f);
                r.set(cx - s * 0.50f, cy - s * 0.36f, cx + s * 0.50f, cy + s * 0.36f);
                c.drawRoundRect(r, s * 0.14f, s * 0.14f, p);
                c.drawLine(cx - s * 0.30f, cy + s * 0.06f, cx + s * 0.30f, cy + s * 0.06f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx + s * 0.28f, cy - s * 0.14f, s * 0.06f, p);
                break;
            }
            case Models.ICON_SECURITY: {
                path.reset();
                path.moveTo(cx, cy - s * 0.52f);
                path.lineTo(cx + s * 0.44f, cy - s * 0.34f);
                path.lineTo(cx + s * 0.40f, cy + s * 0.12f);
                path.quadTo(cx + s * 0.30f, cy + s * 0.42f, cx, cy + s * 0.56f);
                path.quadTo(cx - s * 0.30f, cy + s * 0.42f, cx - s * 0.40f, cy + s * 0.12f);
                path.lineTo(cx - s * 0.44f, cy - s * 0.34f);
                path.close();
                c.drawPath(path, p);
                break;
            }
            case Models.ICON_SYSTEM: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.15f);
                r.set(cx - s * 0.44f, cy - s * 0.46f, cx + s * 0.44f, cy + s * 0.42f);
                c.drawArc(r, -55f, 290f, false, p);
                c.drawLine(cx, cy - s * 0.52f, cx, cy - s * 0.06f, p);
                break;
            }
            case Models.ICON_CAST: {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.13f);
                r.set(cx - s * 0.48f, cy - s * 0.42f, cx + s * 0.48f, cy + s * 0.38f);
                c.drawRoundRect(r, s * 0.10f, s * 0.10f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx - s * 0.28f, cy + s * 0.18f, s * 0.07f, p);
                for (int k = 1; k <= 2; k++) {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(s * 0.12f);
                    float rad = s * (0.14f + k * 0.20f);
                    r2.set(cx - s * 0.28f - rad, cy + s * 0.18f - rad, cx - s * 0.28f + rad, cy + s * 0.18f + rad);
                    c.drawArc(r2, -90f, 90f, false, p);
                }
                break;
            }
        }
        p.setAlpha(255);
        p.setStyle(Paint.Style.FILL);
    }

    // ===================== toast =====================

    void drawToast(Canvas c, long now) {
        if (now >= act.toastUntil || act.toastText == null || act.toastText.isEmpty()) return;
        long left = act.toastUntil - now;
        float a = left < 300 ? left / 300f : 1f;
        tp.setTypeface(tfMedium);
        tp.setTextSize(30f * sc);
        float tw = tp.measureText(act.toastText);
        float padH = 34f * sc;
        float w = Math.min(W - 80f * sc, tw + padH * 2f);
        float h = 66f * sc;
        float x = (W - w) / 2f;
        float y = H - 78f * sc - h / 2f;
        r.set(x, y, x + w, y + h);
        p.setShader(null);
        p.setColor(((int) (0.92f * 255f * a) << 24) | 0x1D2231);
        c.drawRoundRect(r, h / 2f, h / 2f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * sc);
        p.setColor(((int) (0.20f * 255f * a) << 24) | 0xFFFFFF);
        c.drawRoundRect(r, h / 2f, h / 2f, p);
        p.setStyle(Paint.Style.FILL);
        tp.setColor(((int) (255 * a) << 24) | 0xFFFFFF);
        tp.setTextAlign(Paint.Align.CENTER);
        c.drawText(act.toastText, W / 2f, y + h / 2f + 11f * sc, tp);
        tp.setTextAlign(Paint.Align.LEFT);
    }

    // ===================== overlays =====================

    void drawOverlay(Canvas c) {
        c.drawColor(0xD005070C);
        if (act.overlay == MainActivity.OV_KEYBOARD) { drawKeyboard(c); return; }
        if (act.overlay == MainActivity.OV_OPTIONS) { drawOptions(c); return; }
        if (act.overlay == MainActivity.OV_CONFIRM) { drawConfirm(c); return; }
        if (act.overlay == MainActivity.OV_MESSAGE) { drawMessage(c); return; }
    }

    void drawCardBg(Canvas c, RectF rect) {
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255);
        p.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.bottom, 0xFF252B3B, 0xFF1A1F2D, Shader.TileMode.CLAMP));
        c.drawRoundRect(rect, 38f * sc, 38f * sc, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f * sc);
        p.setColor(0x2EFFFFFF);
        c.drawRoundRect(rect, 38f * sc, 38f * sc, p);
        p.setStyle(Paint.Style.FILL);
    }

    void drawConfirm(Canvas c) {
        float cardW = Math.min(W * 0.52f, 1050f * sc);
        float cardH = 420f * sc;
        float cx = (W - cardW) / 2f, top = (H - cardH) / 2f - 20f * sc;
        r.set(cx, top, cx + cardW, top + cardH);
        drawCardBg(c, r);
        drawText(c, act.ovTitle, cx + 56f * sc, top + 92f * sc, 46f * sc, 0xFFFFFFFF, tfBold, Paint.Align.LEFT);
        drawWrapped(c, act.ovMessage, cx + 56f * sc, top + 150f * sc, cardW - 112f * sc, 31f * sc, 0xFFB9C1D2, tfRegular, 46f * sc, 3);

        float bw = (cardW - 112f * sc - 24f * sc) / 2f;
        float bh = 78f * sc;
        float by = top + cardH - 56f * sc - bh;
        String[] labels = {"取消", "确定"};
        for (int i = 0; i < 2; i++) {
            float bx = cx + 56f * sc + i * (bw + 24f * sc);
            r.set(bx, by, bx + bw, by + bh);
            boolean f = act.ovFocus == i;
            if (f) {
                p.setShader(new LinearGradient(bx, by, bx + bw, by + bh, 0xFF3B82F6, 0xFF2563EB, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, bh / 2f, bh / 2f, p);
                p.setShader(null);
            } else {
                p.setShader(null);
                p.setColor(0x18FFFFFF);
                c.drawRoundRect(r, bh / 2f, bh / 2f, p);
            }
            drawText(c, labels[i], bx + bw / 2f, by + bh / 2f + 12f * sc, 32f * sc, f ? 0xFFFFFFFF : 0xFFC9CFDC, tfMedium, Paint.Align.CENTER);
        }
    }

    void drawMessage(Canvas c) {
        float cardW = Math.min(W * 0.56f, 1120f * sc);
        float cardH = 420f * sc;
        float cx = (W - cardW) / 2f, top = (H - cardH) / 2f - 20f * sc;
        r.set(cx, top, cx + cardW, top + cardH);
        drawCardBg(c, r);
        drawText(c, act.ovTitle, cx + 56f * sc, top + 92f * sc, 46f * sc, 0xFFFFFFFF, tfBold, Paint.Align.LEFT);
        drawWrapped(c, act.ovMessage, cx + 56f * sc, top + 150f * sc, cardW - 112f * sc, 30f * sc, 0xFFB9C1D2, tfRegular, 44f * sc, 6);
        float bw = 240f * sc, bh = 72f * sc;
        float bx = cx + (cardW - bw) / 2f, by = top + cardH - 52f * sc - bh;
        r.set(bx, by, bx + bw, by + bh);
        p.setShader(new LinearGradient(bx, by, bx + bw, by, 0xFF3B82F6, 0xFF2563EB, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, bh / 2f, bh / 2f, p);
        p.setShader(null);
        drawText(c, "好的", bx + bw / 2f, by + bh / 2f + 11f * sc, 31f * sc, 0xFFFFFFFF, tfMedium, Paint.Align.CENTER);
    }

    void drawOptions(Canvas c) {
        String[] opts = act.ovOptions;
        if (opts == null) return;
        int n = opts.length;
        float rowH = 76f * sc;
        float cardW = Math.min(W * 0.52f, 1020f * sc);
        float padTop = 96f * sc;
        float cardH = padTop + n * rowH + 40f * sc;
        float maxH = H * 0.86f;
        if (cardH > maxH) { rowH = Math.max(58f * sc, (maxH - padTop - 40f * sc) / n); cardH = maxH; }
        float cx = (W - cardW) / 2f, top = (H - cardH) / 2f;
        r.set(cx, top, cx + cardW, top + cardH);
        drawCardBg(c, r);
        drawText(c, clip(act.ovTitle, cardW - 112f * sc, 44f * sc, tfBold), cx + 56f * sc, top + 76f * sc, 44f * sc, 0xFFFFFFFF, tfBold, Paint.Align.LEFT);
        float y0 = top + padTop;
        for (int i = 0; i < n; i++) {
            float y = y0 + i * rowH;
            boolean f = i == act.ovFocus;
            if (f) {
                r.set(cx + 30f * sc, y + 3f * sc, cx + cardW - 30f * sc, y + rowH - 3f * sc);
                p.setShader(null);
                p.setColor(0x26FFFFFF);
                c.drawRoundRect(r, 20f * sc, 20f * sc, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2f * sc);
                p.setColor(0x30FFFFFF);
                c.drawRoundRect(r, 20f * sc, 20f * sc, p);
                p.setStyle(Paint.Style.FILL);
            }
            drawText(c, clip(opts[i], cardW - 140f * sc, 33f * sc, tfMedium), cx + 56f * sc, y + rowH / 2f + 12f * sc, 33f * sc,
                    f ? 0xFFFFFFFF : 0xFFC1C8D7, f ? tfBold : tfMedium, Paint.Align.LEFT);
        }
    }

    void drawWrapped(Canvas c, String text, float x, float y, float maxW, float size, int color, Typeface tf, float lineH, int maxLines) {
        if (text == null) return;
        tp.setTypeface(tf == null ? tfRegular : tf);
        tp.setTextSize(size);
        tp.setColor(color);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setLetterSpacing(0f);
        int lines = 0;
        for (String para : text.split("\n")) {
            if (para.isEmpty()) { y += lineH; lines++; continue; }
            if (tp.measureText(para) <= maxW) {
                c.drawText(para, x, y, tp); y += lineH; lines++;
            } else {
                StringBuilder cur = new StringBuilder();
                for (int i = 0; i < para.length(); i++) {
                    char ch = para.charAt(i);
                    if (tp.measureText(cur.toString() + ch) > maxW && cur.length() > 0) {
                        c.drawText(cur.toString(), x, y, tp); y += lineH; lines++;
                        cur.setLength(0);
                        if (lines >= maxLines) return;
                    }
                    cur.append(ch);
                }
                if (cur.length() > 0) { c.drawText(cur.toString(), x, y, tp); y += lineH; lines++; }
            }
            if (lines >= maxLines) return;
        }
    }

    // ===================== keyboard =====================

    void buildKeyboard() {
        kbKeys.clear();
        boolean sym = act.kbSymbols, sh = act.kbShift;
        String[][] rows;
        if (!sym) {
            rows = new String[][]{
                    {"1","2","3","4","5","6","7","8","9","0"},
                    {"q","w","e","r","t","y","u","i","o","p"},
                    {"a","s","d","f","g","h","j","k","l","-"},
                    {"z","x","c","v","b","n","m",".","_","DEL"}
            };
        } else {
            rows = new String[][]{
                    {"!","@","#","$","%","^","&","*","(",")"},
                    {"-","_","=","+","[","]","{","}",";",":"},
                    {"'","\"",",",".","<",">","/","?","\\","|"},
                    {"~","`","§","±","×","÷","°","™","®","DEL"}
            };
        }
        float cardW = Math.min(W * 0.78f, 1450f * sc);
        float pad = 44f * sc;
        float gap = 10f * sc;
        float keyW = (cardW - pad * 2f - gap * 9f) / 10f;
        float keyH = 72f * sc;
        float fieldH = 76f * sc;
        float top = (H - (150f * sc + fieldH + 26f * sc + 4f * (keyH + gap) + 18f * sc + 78f * sc + 44f * sc)) / 2f;
        float cardH = 150f * sc + fieldH + 26f * sc + 4f * (keyH + gap) + 18f * sc + 78f * sc + 44f * sc;
        float cx = (W - cardW) / 2f;
        kbCard.set(cx, top, cx + cardW, top + cardH);
        float gridTop = top + 150f * sc + fieldH + 26f * sc;
        kbFieldBottom = top + 150f * sc + fieldH;
        for (int ri = 0; ri < 4; ri++) {
            for (int ci = 0; ci < 10; ci++) {
                String lab = rows[ri][ci];
                KeyItem k = new KeyItem();
                if ("DEL".equals(lab)) { k.kind = 4; k.label = "⌫"; }
                else {
                    k.kind = 0;
                    if (!sym && sh && lab.length() == 1 && Character.isLetter(lab.charAt(0))) lab = lab.toUpperCase();
                    k.label = lab; k.text = lab;
                }
                float x = cx + pad + ci * (keyW + gap);
                float y = gridTop + ri * (keyH + gap);
                k.rect.set(x, y, x + keyW, y + keyH);
                kbKeys.add(k);
            }
        }
        // bottom bar 5 keys
        float barY = gridTop + 4f * (keyH + gap) + 18f * sc;
        float barH = 78f * sc;
        float bw = (cardW - pad * 2f - gap * 4f) / 5f;
        String[] labels = {
                sym ? "abc" : (sh ? "小写" : "⇧ 大写"),
                sym ? "字母" : "符号",
                "空格",
                "取消",
                "连接"
        };
        int[] kinds = {sym ? 2 : 1, 2, 3, 5, 6};
        if (sym) kinds[0] = 2;
        for (int i = 0; i < 5; i++) {
            KeyItem k = new KeyItem();
            k.kind = kinds[i];
            k.label = labels[i];
            float x = cx + pad + i * (bw + gap);
            k.rect.set(x, barY, x + bw, barY + barH);
            kbKeys.add(k);
        }
        kbFocus = Math.max(0, Math.min(kbKeys.size() - 1, kbFocus));
        kbDirty = false;
    }

    void drawKeyboard(Canvas c) {
        if (kbDirty || Math.abs(kbCard.width() - Math.min(W * 0.78f, 1450f * sc)) > 2f) buildKeyboard();
        drawCardBg(c, kbCard);
        drawText(c, act.ovTitle, kbCard.left + 48f * sc, kbCard.top + 68f * sc, 40f * sc, 0xFFFFFFFF, tfBold, Paint.Align.LEFT);
        // password field
        float fx = kbCard.left + 44f * sc, fw = kbCard.width() - 88f * sc;
        r.set(fx, kbCard.top + 100f * sc, fx + fw, kbCard.top + 100f * sc + 76f * sc);
        p.setShader(null);
        p.setColor(0xE60C0F17);
        c.drawRoundRect(r, 20f * sc, 20f * sc, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f * sc);
        p.setColor(0x26FFFFFF);
        c.drawRoundRect(r, 20f * sc, 20f * sc, p);
        p.setStyle(Paint.Style.FILL);
        String pass = act.kbText.toString();
        if (pass.isEmpty()) {
            drawText(c, "输入密码…", fx + 28f * sc, r.top + 48f * sc, 30f * sc, 0xFF6F788B, tfRegular, Paint.Align.LEFT);
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < pass.length(); i++) sb.append("● ");
            drawText(c, sb.toString().trim(), fx + 28f * sc, r.top + 48f * sc, 28f * sc, 0xFFFFFFFF, tfRegular, Paint.Align.LEFT);
        }

        for (int i = 0; i < kbKeys.size(); i++) {
            KeyItem k = kbKeys.get(i);
            boolean f = i == kbFocus;
            boolean special = k.kind >= 1;
            boolean connect = k.kind == 6;
            r.set(k.rect);
            p.setShader(null);
            if (f) {
                p.setColor(0xFFFFFFFF);
                c.drawRoundRect(r, 14f * sc, 14f * sc, p);
            } else if (connect) {
                p.setShader(new LinearGradient(r.left, r.top, r.left, r.bottom, 0xFF3B82F6, 0xFF2563EB, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, 14f * sc, 14f * sc, p);
                p.setShader(null);
            } else {
                p.setColor(special ? 0x22FFFFFF : 0x1CFFFFFF);
                c.drawRoundRect(r, 14f * sc, 14f * sc, p);
            }
            int col = f ? 0xFF0B0E16 : (connect ? 0xFFFFFFFF : 0xFFF2F4F8);
            float fs = 32f * sc;
            if (k.kind == 3 || k.kind == 5 || k.kind == 6 || k.kind == 1 || k.kind == 2) fs = 26f * sc;
            if (k.kind == 4) fs = 30f * sc;
            drawText(c, k.label, r.left + r.width() / 2f, r.top + r.height() / 2f + fs * 0.36f, fs, col,
                    special ? tfMedium : tfRegular, Paint.Align.CENTER);
        }
        drawText(c, "用方向键选择 · 确定键输入 · 返回键取消", kbCard.left + kbCard.width() / 2f,
                kbCard.bottom - 24f * sc, 22f * sc, 0xFF7C8597, tfRegular, Paint.Align.CENTER);
    }

    void handleKeyboardKey(int kc) {
        if (kbDirty) buildKeyboard();
        int n = kbKeys.size();
        if (n == 0) return;
        if (kc == KeyEvent.KEYCODE_BACK) { act.closeOverlay(); return; }
        if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
            if (kbFocus >= 0 && kbFocus < n) act.kbPress(kbKeys.get(kbFocus));
            return;
        }
        if (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN
                || kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT) {
            RectF cur = kbKeys.get(kbFocus).rect;
            float ccx = cur.centerX(), ccy = cur.centerY();
            int best = -1;
            float bestScore = Float.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                if (i == kbFocus) continue;
                RectF o = kbKeys.get(i).rect;
                float dx = o.centerX() - ccx, dy = o.centerY() - ccy;
                boolean dir;
                if (kc == KeyEvent.KEYCODE_DPAD_LEFT) dir = dx < -1f;
                else if (kc == KeyEvent.KEYCODE_DPAD_RIGHT) dir = dx > 1f;
                else if (kc == KeyEvent.KEYCODE_DPAD_UP) dir = dy < -1f;
                else dir = dy > 1f;
                if (!dir) continue;
                float along = (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT) ? Math.abs(dx) : Math.abs(dy);
                float across = (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT) ? Math.abs(dy) : Math.abs(dx);
                // reject candidates not roughly aligned for keyboard grid
                if (across > 1.6f * along + 120f * sc) continue;
                float score = along + across * 2.2f;
                if (score < bestScore) { bestScore = score; best = i; }
            }
            if (best >= 0) { kbFocus = best; invalidate(); }
        }
    }
}
