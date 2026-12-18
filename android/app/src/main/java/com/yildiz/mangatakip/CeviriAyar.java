package com.yildiz.mangatakip;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Türkçe çeviri ayarları: aç/kapat, motor, Gemini anahtarı, durum ve kayıt. */
public class CeviriAyar extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private Ui ui;
    private CheckBox onCb;
    private RadioButton rbGemini, rbGoogle, rbOffline;
    private EditText keyEt, modelEt;
    private LinearLayout geminiBox;
    private TextView status, modelStatus, log, gemErr;
    private Button modelBtn;
    private boolean loading = true;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (isFinishing()) return;
            status.setText(Tercume.status());
            String le = TrPrefs.p(CeviriAyar.this).getString("lastErr", "");
            gemErr.setText(le.isEmpty() ? "" : "⚠ Gemini son denemede çalışmadı (" + le + "). Bu yüzden Google Çeviri kullanıldı — anahtarı \"Dene\" ile kontrol et.");
            gemErr.setVisibility(le.isEmpty() ? View.GONE : View.VISIBLE);
            main.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        ui = new Ui(this);
        ScrollView[] sv = new ScrollView[1];
        LinearLayout root = ui.page(sv);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        Button back = ui.button("‹", false);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        back.setPadding(0, 0, 0, ui.px(4));
        back.setOnClickListener(v -> finish());
        head.addView(back, new LinearLayout.LayoutParams(ui.px(46), ui.px(46)));
        TextView title = ui.text("Türkçe çeviri", 24, Ui.TEXT, true);
        title.setPadding(ui.px(12), 0, 0, 0);
        head.addView(title);
        root.addView(head);

        LinearLayout c0 = ui.card(root, null);
        onCb = check("İndirilen bölümleri Türkçeye çevir");
        onCb.setTypeface(Typeface.DEFAULT_BOLD);
        c0.addView(onCb);
        c0.addView(ui.text("Çevrimdışı okuma açık olan mangalarda inen her bölüm arka planda çevrilir. "
            + "Okurken Türkçe hali gösterilir; sağ alttaki TR/EN düğmesiyle aslına bakabilirsin.", 12, Ui.SUB, false), ui.top(4));
        status = ui.text("", 14, Ui.OK, false);
        c0.addView(status, ui.top(10));
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        Button now = ui.button("Bekleyenleri çevir", false);
        now.setOnClickListener(v -> { Tercume.enqueueMissing(this); Toast.makeText(this, "Çevrilmemiş bölümler sıraya alındı", Toast.LENGTH_SHORT).show(); });
        Button redo = ui.button("Hepsini yeniden çevir", false);
        redo.setOnClickListener(v -> new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setMessage("Kayıtlı bölümlerin çevirileri silinip baştan çevrilsin mi? (Örneğin Gemini anahtarını yeni girdiysen)")
            .setPositiveButton("Yeniden çevir", (d, w) -> new Thread(() -> Tercume.redoAll(getApplicationContext())).start())
            .setNegativeButton("Vazgeç", null).show());
        r.addView(now, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(0, -2, 1f);
        rl.leftMargin = ui.px(8);
        r.addView(redo, rl);
        c0.addView(r, ui.top(8));

        LinearLayout c1 = ui.card(root, "Çeviri motoru");
        RadioGroup rg = new RadioGroup(this);
        rbGemini = ui.radio("Gemini – en kaliteli, doğal Türkçe (anahtar gerekir)");
        rbGoogle = ui.radio("Google Çeviri – ücretsiz, anahtarsız, hızlı");
        rbOffline = ui.radio("Çevrimdışı – internetsiz, daha kaba");
        rbGemini.setId(View.generateViewId());
        rbGoogle.setId(View.generateViewId());
        rbOffline.setId(View.generateViewId());
        rg.addView(rbGemini);
        rg.addView(rbGoogle);
        rg.addView(rbOffline);
        c1.addView(rg);
        c1.addView(ui.text("Gemini çalışmazsa (kota, hata, anahtar yok) Google Çeviri'ye, internet yoksa çevrimdışı pakete geçer.", 12, Ui.SUB, false), ui.top(4));

        geminiBox = ui.card(root, "Gemini");
        keyEt = ui.edit("Gemini API anahtarı", true);
        geminiBox.addView(keyEt, ui.top(4));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button getKey = ui.button("Anahtar al", false);
        getKey.setOnClickListener(v -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))); } catch (Exception ignored) { }
        });
        Button test = ui.button("Dene", false);
        test.setOnClickListener(v -> testKey());
        row.addView(getKey, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams h2 = new LinearLayout.LayoutParams(0, -2, 1f);
        h2.leftMargin = ui.px(8);
        row.addView(test, h2);
        geminiBox.addView(row, ui.top(8));
        gemErr = ui.text("", 13, Ui.WARN, false);
        geminiBox.addView(gemErr, ui.top(8));
        geminiBox.addView(ui.text("Model (boş bırakırsan " + TrPrefs.DEFAULT_MODEL + ")", 13, Ui.SUB, false), ui.top(12));
        modelEt = ui.edit(TrPrefs.DEFAULT_MODEL, false);
        geminiBox.addView(modelEt, ui.top(4));
        geminiBox.addView(ui.text("Yazılar telefonda okunur, bölümün tamamı tek istekte bağlamıyla çevrilir: ücretsiz anahtarla günde yüzlerce bölüm yeter. Google Çeviri ile çevrilen bölümler Gemini çalışınca kendiliğinden yeniden çevrilir.", 12, Ui.SUB, false), ui.top(6));

        LinearLayout c4 = ui.card(root, "Çevrimdışı dil paketi");
        modelStatus = ui.text("Kontrol ediliyor…", 14, Ui.SUB, false);
        c4.addView(modelStatus);
        modelBtn = ui.button("İndir (yaklaşık 30 MB)", false);
        modelBtn.setOnClickListener(v -> download());
        c4.addView(modelBtn, ui.top(8));

        LinearLayout c6 = ui.card(root, "Son olaylar");
        log = ui.text(Kayit.all(), 11, Ui.SUB, false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setMaxLines(40);
        log.setTextIsSelectable(true);
        c6.addView(log);
        LinearLayout lr = new LinearLayout(this);
        lr.setOrientation(LinearLayout.HORIZONTAL);
        Button refresh = ui.button("Yenile", false);
        refresh.setOnClickListener(v -> log.setText(Kayit.all()));
        Button copy = ui.button("Kopyala", false);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Çeviri kaydı", "Motor " + TrPrefs.engine(this) + "\n" + Kayit.all()));
            Toast.makeText(this, "Kopyalandı", Toast.LENGTH_SHORT).show();
        });
        lr.addView(refresh, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, -2, 1f);
        cl.leftMargin = ui.px(8);
        lr.addView(copy, cl);
        c6.addView(lr, ui.top(8));

        setContentView(sv[0]);

        loading = true;
        onCb.setChecked(TrPrefs.on(this));
        String eng = TrPrefs.engine(this);
        rbGemini.setChecked("gemini".equals(eng));
        rbGoogle.setChecked("google".equals(eng));
        rbOffline.setChecked("offline".equals(eng));
        geminiBox.setVisibility("gemini".equals(eng) ? View.VISIBLE : View.GONE);
        keyEt.setText(TrPrefs.key(this));
        modelEt.setText(TrPrefs.p(this).getString("model", ""));
        loading = false;

        rg.setOnCheckedChangeListener((g, id) -> {
            geminiBox.setVisibility(id == rbGemini.getId() ? View.VISIBLE : View.GONE);
            save();
        });
        onCb.setOnCheckedChangeListener((b, on) -> {
            save();
            if (on) Tercume.enqueueMissing(this);
        });
    }

    private CheckBox check(String s) {
        CheckBox c = new CheckBox(this);
        c.setText(s);
        c.setTextColor(Ui.TEXT);
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        return c;
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkModel();
        main.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(tick);
        save();
    }

    private void save() {
        if (loading || keyEt == null) return;
        TrPrefs.p(this).edit()
            .putBoolean("on", onCb.isChecked())
            .putString("engine", rbOffline.isChecked() ? "offline" : rbGoogle.isChecked() ? "google" : "gemini")
            .putString("key", keyEt.getText().toString().trim())
            .putString("model", modelEt.getText().toString().trim())
            .apply();
    }

    private void checkModel() {
        new Thread(() -> {
            boolean r = Ceviri.offlineReady();
            main.post(() -> {
                if (isFinishing()) return;
                modelStatus.setText(r ? "✓ İndirildi, internetsiz çalışır" : "İndirilmedi (internet yokken son çare olarak kullanılır)");
                modelStatus.setTextColor(r ? Ui.OK : Ui.SUB);
                modelBtn.setVisibility(r ? View.GONE : View.VISIBLE);
            });
        }).start();
    }

    private void download() {
        ProgressBar bar = new ProgressBar(this);
        bar.setPadding(0, ui.px(16), 0, ui.px(16));
        AlertDialog d = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("Türkçe paket indiriliyor").setView(bar).setCancelable(false).show();
        new Thread(() -> {
            String err = null;
            try { Ceviri.downloadOffline(); } catch (Exception e) { err = e.getMessage(); }
            final String fe = err;
            main.post(() -> {
                try { d.dismiss(); } catch (Exception ignored) { }
                if (isFinishing()) return;
                checkModel();
                Toast.makeText(this, fe == null ? "Paket hazır ✓" : "İndirilemedi: " + fe, Toast.LENGTH_LONG).show();
            });
        }).start();
    }

    private void testKey() {
        save();
        String key = keyEt.getText().toString().trim();
        if (key.isEmpty()) { Toast.makeText(this, "Önce anahtarı yapıştır.", Toast.LENGTH_SHORT).show(); return; }
        String model = TrPrefs.model(this);
        Toast.makeText(this, "Deneniyor…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            try { msg = "✓ Çalışıyor\n\n\"What did you say?!\" → " + Ceviri.testKey(key, model); }
            catch (Exception e) { msg = "Olmadı: " + e.getMessage(); }
            final String fm = msg;
            main.post(() -> {
                if (isFinishing()) return;
                new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                    .setTitle("Gemini testi").setMessage(fm).setPositiveButton("Tamam", null).show();
            });
        }).start();
    }
}
