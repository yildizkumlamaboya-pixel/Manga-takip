package com.yildiz.mangatakip;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;

import org.json.JSONObject;

/** Asistan uygulamasının "son okuduğum mangayı aç" komutu: okuyucuyu son bölümden açar. */
public class SonActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent i = null;
        try {
            String t = getSharedPreferences(Checker.PREFS, MODE_PRIVATE).getString("sonOkunan", null);
            if (t != null) {
                JSONObject o = new JSONObject(t);
                i = ReaderActivity.intent(this, o.getString("s"), o.optString("t"), o.optString("c", "[]"), o.getDouble("n"));
            }
        } catch (Exception ignored) { }
        if (i == null) i = new Intent(this, MainActivity.class); // henüz bölüm okunmamış: liste
        startActivity(i);
        finish();
    }

    static void kaydet(SharedPreferences p, String seri, String baslik, String bolumler, double num) {
        if (seri == null || num < 0) return;
        try {
            p.edit().putString("sonOkunan", new JSONObject().put("s", seri).put("t", baslik == null ? "" : baslik)
                .put("c", bolumler == null ? "[]" : bolumler).put("n", num).toString()).apply();
        } catch (Exception ignored) { }
    }
}
