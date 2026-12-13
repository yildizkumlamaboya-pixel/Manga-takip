package com.yildiz.mangatakip;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;

/** Ekranların ortak görünümü (koyu tema). */
final class Ui {
    static final int BG = 0xFF120F1A, CARD = 0xFF1E1A2B, ACCENT = 0xFF7C4DFF,
        TEXT = 0xFFECE8F5, SUB = 0xFFA79FBF, OK = 0xFF4CD08A, WARN = 0xFFFFB74D;

    private final Activity a;
    final float dp;

    Ui(Activity a) {
        this.a = a;
        dp = a.getResources().getDisplayMetrics().density;
        a.getWindow().setStatusBarColor(BG);
        a.getWindow().setNavigationBarColor(BG);
    }

    int px(float v) { return Math.round(v * dp); }

    /** Kaydırılabilir sayfa; içine eklenecek dikey kutuyu döner. */
    LinearLayout page(ScrollView[] out) {
        ScrollView scroll = new ScrollView(a);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(px(18), px(22), px(18), px(30));
        scroll.addView(root);
        out[0] = scroll;
        return root;
    }

    LinearLayout.LayoutParams top(int dpTop) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = px(dpTop);
        return lp;
    }

    TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    LinearLayout card(LinearLayout root, String title) {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(px(16), px(14), px(16), px(16));
        GradientDrawable d = new GradientDrawable();
        d.setColor(CARD);
        d.setCornerRadius(px(14));
        c.setBackground(d);
        if (title != null) {
            TextView t = text(title, 16, TEXT, true);
            t.setPadding(0, 0, 0, px(6));
            c.addView(t);
        }
        root.addView(c, top(12));
        return c;
    }

    Button button(String s, boolean primary) {
        Button b = new Button(a);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable d = new GradientDrawable();
        d.setColor(primary ? ACCENT : 0xFF2E2842);
        d.setCornerRadius(px(12));
        b.setBackground(d);
        b.setPadding(px(12), px(10), px(12), px(10));
        return b;
    }

    RadioButton radio(String s) {
        RadioButton r = new RadioButton(a);
        r.setText(s);
        r.setTextColor(TEXT);
        r.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        r.setPadding(px(6), px(8), 0, px(8));
        return r;
    }

    EditText edit(String hint, boolean secret) {
        EditText e = new EditText(a);
        e.setHint(hint);
        e.setHintTextColor(0xFF6E6787);
        e.setTextColor(TEXT);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_URI));
        GradientDrawable d = new GradientDrawable();
        d.setColor(0xFF15121F);
        d.setStroke(px(1), 0xFF3A3352);
        d.setCornerRadius(px(10));
        e.setBackground(d);
        e.setPadding(px(12), px(12), px(12), px(12));
        return e;
    }

    /** Durum satırı: solda başlık + açıklama, sağda düğme. */
    static final class Row {
        LinearLayout view;
        TextView title, sub;
        Button action;
    }

    Row row(LinearLayout parent, String title, String actionText) {
        Row r = new Row();
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setPadding(0, px(8), 0, px(8));
        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        r.title = text(title, 15, TEXT, true);
        r.sub = text("", 13, SUB, false);
        texts.addView(r.title);
        texts.addView(r.sub);
        l.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        r.action = button(actionText, false);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-2, -2);
        bl.leftMargin = px(10);
        l.addView(r.action, bl);
        parent.addView(l, new LinearLayout.LayoutParams(-1, -2));
        r.view = l;
        return r;
    }
}
