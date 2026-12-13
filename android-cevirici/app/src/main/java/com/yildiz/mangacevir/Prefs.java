package com.yildiz.mangacevir;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String DEFAULT_MODEL = "gemini-flash-latest";

    private Prefs() { }

    static SharedPreferences p(Context c) { return c.getSharedPreferences("ayar", Context.MODE_PRIVATE); }

    /** "gemini" ya da "offline" */
    static String engine(Context c) { return p(c).getString("engine", "gemini"); }

    static String key(Context c) { return p(c).getString("key", "").trim(); }

    /** Gemini cevabı gelene kadar çevrimdışı taslak göster */
    static boolean preview(Context c) { return p(c).getBoolean("preview", true); }

    /** Açık bölümü arka planda baştan sona çevir */
    static boolean prefetch(Context c) { return p(c).getBoolean("prefetch", true); }

    static String model(Context c) {
        String m = p(c).getString("model", "").trim();
        return m.isEmpty() ? DEFAULT_MODEL : m;
    }
}
