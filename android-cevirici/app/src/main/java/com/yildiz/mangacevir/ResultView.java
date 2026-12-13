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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Ekranın üstüne çizilen çeviri katmanı: İngilizce satırları baloncuğun zemin rengiyle siler,
 * Türkçesini baloncuğun iç alanına sığdırarak yazar.
 * Dokunmatik modda (erişilebilirlik kapalıyken) baloncuğa dokununca aslı görünür, boş yere dokununca kapanır.
 */
final class ResultView extends View {
    private static final Locale TR = new Locale("tr", "TR");
    private List<Block> blocks;
    private final Runnable onClose;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint measure = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface face = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final float dp, sp;
    private final int[] loc = new int[2];

    ResultView(Context c, List<Block> blocks, Runnable onClose) {
        super(c);
        this.blocks = new ArrayList<>(blocks);
        this.onClose = onClose;
        dp = c.getResources().getDisplayMetrics().density;
        sp = c.getResources().getDisplayMetrics().scaledDensity;
        measure.setTypeface(face);
        fill.setStyle(Paint.Style.FILL);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(1.5f * dp);
    }

    /** Önizlemeden son çeviriye geçerken pencereyi kapatmadan içeriği değiştirir. */
    void setBlocks(List<Block> b) {
        blocks = new ArrayList<>(b);
        invalidate();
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
                c.drawRect(r, fill);
            }
            // 2) yazı baloncuğa hiç sığmadıysa arkasına zemin rengi koy
            if (b.needBack) {
                fill.setColor(b.bg);
                c.drawRoundRect(b.rect, 8 * dp, 8 * dp, fill);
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
        if (b.upper) text = text.toUpperCase(TR);
        RectF area = local(b.area != null ? b.area : b.box);
        float inner = 2 * dp;
        float minPx = 8 * sp;
        // orijinal yazıdan büyük olmasın
        float maxPx = Math.max(minPx, Math.min(30 * sp, b.lineH * 1.2f));

        RectF rect = new RectF(area);
        int w = Math.max(8, (int) (rect.width() - 2 * inner)), h = Math.max(8, (int) (rect.height() - 2 * inner));
        float size = fit(text, w, h, minPx, maxPx);
        boolean ok = fits(text, w, h, size);
        b.needBack = false;
        if (!ok) {
            // en küçük boyutta bile sığmadı: alanı biraz büyüt ve arkasını boya
            for (int step = 1; step <= 6 && !ok; step++) {
                RectF cand = grow(area, 1f + step * 0.08f);
                int w2 = Math.max(8, (int) (cand.width() - 2 * inner)), h2 = Math.max(8, (int) (cand.height() - 2 * inner));
                float s2 = fit(text, w2, h2, minPx, maxPx);
                if (fits(text, w2, h2, s2) || step == 6) { rect = cand; w = w2; size = s2; ok = true; }
            }
            b.needBack = true;
        }

        TextPaint tp = new TextPaint(measure);
        tp.setTextSize(size);
        tp.setColor(b.fg);
        if (!b.bubble) {
            boolean lightText = (Color.red(b.fg) * 299 + Color.green(b.fg) * 587 + Color.blue(b.fg) * 114) / 1000 > 140;
            tp.setShadowLayer(2.5f * dp, 0, 0, lightText ? 0xCC000000 : 0xCCFFFFFF);
        }
        StaticLayout lay = make(text, w, tp);
        float need = lay.getHeight() + 2 * inner;
        if (need > rect.height()) {
            rect.inset(0, -(need - rect.height()) / 2f);
            keepInside(rect);
            b.needBack = true;
        }
        b.rect = rect;
        b.layout = lay;
    }

    private RectF grow(RectF r, float g) {
        float cx = r.centerX(), cy = r.centerY();
        float w = r.width() * g, h = r.height() * g;
        if (getWidth() > 0) w = Math.min(w, getWidth());
        if (getHeight() > 0) h = Math.min(h, getHeight());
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

    /** Kutuya sığan en büyük yazı boyutu (kelime bölmeden), [minPx, maxPx] arasında. */
    private float fit(String text, int w, int h, float minPx, float maxPx) {
        if (!fits(text, w, h, minPx)) return minPx;
        if (fits(text, w, h, maxPx)) return maxPx;
        float lo = minPx, hi = maxPx;
        for (int i = 0; i < 10; i++) {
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
            .setLineSpacing(0f, 0.92f)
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
