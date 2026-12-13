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

    static String model(Context c) {
        String m = p(c).getString("model", "").trim();
        return m.isEmpty() ? DEFAULT_MODEL : m;
    }
}
