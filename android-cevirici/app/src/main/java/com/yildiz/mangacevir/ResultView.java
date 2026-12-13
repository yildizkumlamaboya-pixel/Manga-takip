package com.yildiz.mangacevir;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;

import java.util.List;

/**
 * Ekranın üstüne çizilen çeviri katmanı: İngilizce satırları baloncuğun zemin rengiyle siler,
 * Türkçesini baloncuğun içine sığdırarak yazar. Baloncuğa dokununca aslı görünür,
 * boş bir yere dokununca katman kapanır.
 */
final class ResultView extends View {
    private final List<Block> blocks;
    private final Runnable onClose;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint measure = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface face = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final float dp, sp;
    private final int[] loc = new int[2];

    ResultView(Context c, List<Block> blocks, Runnable onClose) {
        super(c);
        this.blocks = blocks;
        this.onClose = onClose;
        dp = c.getResources().getDisplayMetrics().density;
        sp = c.getResources().getDisplayMetrics().scaledDensity;
        measure.setTypeface(face);
        fill.setStyle(Paint.Style.FILL);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(1.5f * dp);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        getLocationOnScreen(loc);
        for (Block bl : blocks) bl.layout = null;
    }

    private RectF local(RectF r) {
        RectF o = new RectF(r);
        o.offset(-loc[0], -loc[1]);
        return o;
    }

    @Override
    protected void onDraw(Canvas c) {
        for (Block b : blocks) {
            if (b.layout == null) prepare(b);
            if (b.layout == null) continue;
            if (b.showSrc) {
                // aslı görünsün, sadece yerini belli et
                outline.setColor(0x99FF4081);
                c.drawRoundRect(b.rect, 6 * dp, 6 * dp, outline);
                continue;
            }
            // 1) İngilizce satırları zemin rengiyle sil
            fill.setColor(b.bg);
            float pad = Math.max(2f, b.lineH * 0.2f);
            for (RectF ln : b.lines) {
                RectF r = local(ln);
                r.inset(-pad, -pad);
                c.drawRoundRect(r, pad, pad, fill);
            }
            // 2) Türkçe yazı baloncuğa sığmadıysa arkasına zemin rengi koy
            if (b.needBack) {
                fill.setColor(b.bg);
                c.drawRoundRect(b.rect, 10 * dp, 10 * dp, fill);
            }
            // 3) Türkçeyi yaz
            c.save();
            c.translate(b.rect.centerX() - b.layout.getWidth() / 2f, b.rect.centerY() - b.layout.getHeight() / 2f);
            b.layout.draw(c);
            c.restore();
        }
    }

    private void prepare(Block b) {
        String text = b.tr == null ? "" : b.tr;
        RectF base = local(b.area != null ? b.area : b.box);
        float inner = 3 * dp;
        float minW = 44 * dp;
        if (base.width() < minW) base.inset(-(minW - base.width()) / 2f, 0);
        if (base.height() < 22 * dp) base.inset(0, -(22 * dp - base.height()) / 2f);

        float good = 11 * sp;
        RectF chosen = null;
        float size = 7 * sp;
        for (int step = 0; step <= 8; step++) {
            float g = 1f + step * 0.1f;
            RectF cand = grow(base, g);
            int w = (int) (cand.width() - 2 * inner), h = (int) (cand.height() - 2 * inner);
            if (w <= 8 || h <= 8) continue;
            size = fit(text, w, h);
            chosen = cand;
            if (size >= good) break;
        }
        if (chosen == null) chosen = grow(base, 1f);
        int w = Math.max(8, (int) (chosen.width() - 2 * inner));

        TextPaint tp = new TextPaint(measure);
        tp.setTextSize(Math.max(size, 7 * sp));
        tp.setColor(b.fg);
        // açık yazıya koyu, koyu yazıya açık ince kenar: her zeminde okunur
        boolean lightText = (Color.red(b.fg) * 299 + Color.green(b.fg) * 587 + Color.blue(b.fg) * 114) / 1000 > 140;
        if (!b.bubble) tp.setShadowLayer(2.5f * dp, 0, 0, lightText ? 0xCC000000 : 0xCCFFFFFF);
        StaticLayout lay = make(text, w, tp);

        // sığmadıysa alanı yazıya göre uzat
        float need = lay.getHeight() + 2 * inner;
        if (need > chosen.height()) {
            float extra = (need - chosen.height()) / 2f;
            chosen.inset(0, -extra);
            keepInside(chosen);
        }
        RectF original = local(b.area != null ? b.area : b.box);
        b.needBack = chosen.width() > original.width() * 1.05f || chosen.height() > original.height() * 1.05f || !b.bubble;
        b.rect = chosen;
        b.layout = lay;
    }

    private RectF grow(RectF r, float g) {
        float cx = r.centerX(), cy = r.centerY();
        float w = Math.min(r.width() * g, getWidth() > 0 ? getWidth() : r.width() * g);
        float h = Math.min(r.height() * g, getHeight() > 0 ? getHeight() : r.height() * g);
        RectF o = new RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
        keepInside(o);
        return o;
    }

    private void keepInside(RectF o) {
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) return;
        if (o.width() > vw) { o.left = 0; o.right = vw; }
        if (o.height() > vh) { o.top = 0; o.bottom = vh; }
        if (o.left < 0) o.offset(-o.left, 0);
        if (o.top < 0) o.offset(0, -o.top);
        if (o.right > vw) o.offset(vw - o.right, 0);
        if (o.bottom > vh) o.offset(0, vh - o.bottom);
    }

    /** Verilen kutuya sığan en büyük yazı boyutu (kelime bölmeden). */
    private float fit(String text, int w, int h) {
        float lo = 7 * sp, hi = 30 * sp;
        if (!fits(text, w, h, lo)) return lo;
        for (int i = 0; i < 12; i++) {
            float mid = (lo + hi) / 2f;
            if (fits(text, w, h, mid)) lo = mid; else hi = mid;
        }
        return lo;
    }

    private boolean fits(String text, int w, int h, float size) {
        measure.setTextSize(size);
        for (String word : text.split("\\s+")) if (measure.measureText(word) > w) return false;
        return make(text, w, measure).getHeight() <= h;
    }

    private static StaticLayout make(String text, int w, TextPaint tp) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), tp, w)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 0.95f)
            .setIncludePad(false)
            .build();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
            float x = e.getX(), y = e.getY();
            for (Block b : blocks) {
                if (b.rect != null && b.rect.contains(x, y) && b.src != null && !b.src.isEmpty()) {
                    b.showSrc = !b.showSrc;
                    invalidate();
                    return true;
                }
            }
            onClose.run();
        }
        return true;
    }
}
