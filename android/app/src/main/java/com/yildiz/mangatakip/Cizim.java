package com.yildiz.mangatakip;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import java.util.List;
import java.util.Locale;

/**
 * Türkçe yazıyı resmin üstüne kalıcı olarak çizer: İngilizce satırları baloncuğun zemin rengiyle
 * siler, Türkçesini baloncuğun iç alanına sığdırır. Koordinatlar tam resim pikselidir.
 */
final class Cizim {
    private Cizim() { }

    private static final Locale TR = new Locale("tr", "TR");
    private static final Typeface FACE = Typeface.create("sans-serif-condensed", Typeface.BOLD);

    /** Tüm blokların yazı yerleşimini hesaplar (resim boyutu W x H). */
    static void prepare(List<Block> blocks, int W, int H) {
        TextPaint measure = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        measure.setTypeface(FACE);
        for (Block b : blocks) prepare(b, W, H, measure);
    }

    private static void prepare(Block b, int W, int H, TextPaint measure) {
        String text = b.tr == null ? "" : b.tr;
        if (b.upper) text = text.toUpperCase(TR);
        RectF area = new RectF(b.area != null ? b.area : b.box);
        float lh = Math.max(8f, b.lineH);
        float inner = Math.max(2f, lh * 0.12f);
        float minPx = Math.max(9f, lh * 0.55f);
        float maxPx = Math.max(minPx, lh * 1.2f); // orijinal yazıdan büyük olmasın

        RectF rect = new RectF(area);
        int w = Math.max(8, (int) (rect.width() - 2 * inner)), h = Math.max(8, (int) (rect.height() - 2 * inner));
        float size = fit(text, w, h, minPx, maxPx, measure);
        boolean ok = fits(text, w, h, size, measure);
        b.needBack = false;
        if (!ok) {
            // en küçük boyutta bile sığmadı: alanı biraz büyüt, arkasını boya
            for (int step = 1; step <= 6 && !ok; step++) {
                RectF cand = grow(area, 1f + step * 0.08f, W, H);
                int w2 = Math.max(8, (int) (cand.width() - 2 * inner)), h2 = Math.max(8, (int) (cand.height() - 2 * inner));
                float s2 = fit(text, w2, h2, minPx, maxPx, measure);
                if (fits(text, w2, h2, s2, measure) || step == 6) { rect = cand; w = w2; size = s2; ok = true; }
            }
            b.needBack = true;
        }
        TextPaint tp = new TextPaint(measure);
        tp.setTextSize(size);
        tp.setColor(b.fg);
        if (!b.bubble) {
            boolean lightText = (Color.red(b.fg) * 299 + Color.green(b.fg) * 587 + Color.blue(b.fg) * 114) / 1000 > 140;
            tp.setShadowLayer(Math.max(1.5f, lh * 0.12f), 0, 0, lightText ? 0xCC000000 : 0xCCFFFFFF);
        }
        StaticLayout lay = make(text, w, tp);
        float need = lay.getHeight() + 2 * inner;
        if (need > rect.height()) {
            rect.inset(0, -(need - rect.height()) / 2f);
            keepInside(rect, W, H);
            b.needBack = true;
        }
        b.rect = rect;
        b.layout = lay;
    }

    /** Resmin [top, top+h) parçasını çizen tuvale, o parçaya değen blokları çizer. */
    static void draw(Canvas c, List<Block> blocks, int top, int h) {
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        c.save();
        c.translate(0, -top);
        for (Block b : blocks) {
            if (b.layout == null || b.rect == null) continue;
            RectF span = new RectF(b.rect);
            for (RectF ln : b.lines) span.union(ln);
            if (span.bottom < top || span.top > top + h) continue;
            fill.setColor(b.bg);
            float pad = Math.max(2f, b.lineH * 0.2f);
            for (RectF ln : b.lines) {
                RectF r = new RectF(ln);
                r.inset(-pad, -pad);
                c.drawRect(r, fill);
            }
            if (b.needBack) {
                float rad = Math.max(4f, b.lineH * 0.5f);
                c.drawRoundRect(b.rect, rad, rad, fill);
            }
            c.save();
            c.translate(b.rect.centerX() - b.layout.getWidth() / 2f, b.rect.centerY() - b.layout.getHeight() / 2f);
            b.layout.draw(c);
            c.restore();
        }
        c.restore();
    }

    private static RectF grow(RectF r, float g, int W, int H) {
        float cx = r.centerX(), cy = r.centerY();
        float w = Math.min(r.width() * g, W), h = Math.min(r.height() * g, H);
        RectF o = new RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
        keepInside(o, W, H);
        return o;
    }

    private static void keepInside(RectF o, int W, int H) {
        if (o.width() > W) { o.left = 0; o.right = W; }
        if (o.height() > H) { o.top = 0; o.bottom = H; }
        if (o.left < 0) o.offset(-o.left, 0);
        if (o.top < 0) o.offset(0, -o.top);
        if (o.right > W) o.offset(W - o.right, 0);
        if (o.bottom > H) o.offset(0, H - o.bottom);
    }

    private static float fit(String text, int w, int h, float minPx, float maxPx, TextPaint m) {
        if (!fits(text, w, h, minPx, m)) return minPx;
        if (fits(text, w, h, maxPx, m)) return maxPx;
        float lo = minPx, hi = maxPx;
        for (int i = 0; i < 10; i++) {
            float mid = (lo + hi) / 2f;
            if (fits(text, w, h, mid, m)) lo = mid; else hi = mid;
        }
        return lo;
    }

    private static boolean fits(String text, int w, int h, float size, TextPaint m) {
        m.setTextSize(size);
        for (String word : text.split("\\s+")) if (m.measureText(word) > w) return false;
        return make(text, w, m).getHeight() <= h;
    }

    private static StaticLayout make(String text, int w, TextPaint tp) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), tp, w)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 0.92f)
            .setIncludePad(false)
            .build();
    }
}
