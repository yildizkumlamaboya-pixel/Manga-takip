package com.yildiz.mangatakip;

import android.content.Context;
import android.content.SharedPreferences;

/** Türkçe çeviri ayarları. */
final class TrPrefs {
    static final String DEFAULT_MODEL = "gemini-flash-latest";

    private TrPrefs() { }

    static SharedPreferences p(Context c) { return c.getSharedPreferences("ceviri", Context.MODE_PRIVATE); }

    /** İndirilen bölümleri çevir */
    static boolean on(Context c) { return p(c).getBoolean("on", true); }

    /** "gemini", "google" ya da "offline" */
    static String engine(Context c) { return p(c).getString("engine", "gemini"); }

    static String key(Context c) { return p(c).getString("key", "").trim(); }

    static String model(Context c) {
        String m = p(c).getString("model", "").trim();
        return m.isEmpty() ? DEFAULT_MODEL : m;
    }
}
