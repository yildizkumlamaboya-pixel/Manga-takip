package com.yildiz.mangacevir;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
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

/** Ayarlar: çeviri motoru, Gemini anahtarı, önceden çeviri, çevrimdışı paket, güncelleme. */
public class SettingsActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private Ui ui;
    private RadioButton rbGemini, rbGoogle, rbOffline;
    private EditText keyEt, modelEt;
    private CheckBox previewCb, prefetchCb;
    private LinearLayout geminiBox;
    private TextView modelStatus;
    private Button modelBtn;
    private boolean loading = true;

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
        TextView title = ui.text("Ayarlar", 24, Ui.TEXT, true);
        title.setPadding(ui.px(12), 0, 0, 0);
        head.addView(title);
        root.addView(head);

        // çeviri motoru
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
        c1.addView(ui.text("Gemini çalışmazsa (kota, hata, anahtar yok) beklemeden Google Çeviri'ye, internet yoksa çevrimdışı pakete geçer.", 12, Ui.SUB, false), ui.top(4));

        // Gemini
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
        TextView ml = ui.text("Model (boş bırakırsan " + Prefs.DEFAULT_MODEL + ")", 13, Ui.SUB, false);
        geminiBox.addView(ml, ui.top(12));
        modelEt = ui.edit(Prefs.DEFAULT_MODEL, false);
        geminiBox.addView(modelEt, ui.top(4));
        previewCb = check("Hızlı önizleme: Gemini cevabı gelene kadar Google Çeviri taslağını göster");
        geminiBox.addView(previewCb, ui.top(10));
        geminiBox.addView(ui.text("Japonca, Korece, Çince ham sayfaları da çevirir.", 12, Ui.SUB, false), ui.top(4));

        // önceden çeviri
        LinearLayout c3 = ui.card(root, "Bölümü önceden çevir");
        prefetchCb = check("Açık olan bölümün bütün sayfalarını arka planda çevir; kaydırınca beklemeden gelsin");
        c3.addView(prefetchCb);
        c3.addView(ui.text("Erişilebilirlik izni gerekir (sayfa adresini okumak için). Bölümdeki resimleri uygulama kendisi indirir; "
            + "Gemini kotası ücretsiz anahtarda sınırlıysa bölüm başına biraz daha uzun sürer.", 12, Ui.SUB, false), ui.top(4));

        // çevrimdışı paket
        LinearLayout c4 = ui.card(root, "Çevrimdışı dil paketi");
        modelStatus = ui.text("Kontrol ediliyor…", 14, Ui.SUB, false);
        c4.addView(modelStatus);
        modelBtn = ui.button("İndir (yaklaşık 30 MB)", false);
        modelBtn.setOnClickListener(v -> download());
        c4.addView(modelBtn, ui.top(8));
        c4.addView(ui.text("İnternet yokken son çare olarak kullanılır. Wi-Fi'deyken kendiliğinden de iner.", 12, Ui.SUB, false), ui.top(4));

        // son olaylar
        LinearLayout c6 = ui.card(root, "Son olaylar");
        TextView log = ui.text(Kayit.all(), 11, Ui.SUB, false);
        log.setTypeface(android.graphics.Typeface.MONOSPACE);
        log.setMaxLines(40);
        log.setTextIsSelectable(true);
        c6.addView(log);
        LinearLayout lr = new LinearLayout(this);
        lr.setOrientation(LinearLayout.HORIZONTAL);
        Button refresh = ui.button("Yenile", false);
        refresh.setOnClickListener(v -> log.setText(Kayit.all()));
        Button copy = ui.button("Kopyala", false);
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Manga Çevirici kayıt",
                "Sürüm " + Updater.installedName(this) + " · motor " + Prefs.engine(this) + "\n" + Kayit.all()));
            Toast.makeText(this, "Kopyalandı – sohbete yapıştırabilirsin", Toast.LENGTH_SHORT).show();
        });
        lr.addView(refresh, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, -2, 1f);
        cl.leftMargin = ui.px(8);
        lr.addView(copy, cl);
        c6.addView(lr, ui.top(8));

        // güncelleme
        LinearLayout c5 = ui.card(root, "Uygulama");
        c5.addView(ui.text("Sürüm " + Updater.installedName(this), 14, Ui.SUB, false));
        Button upd = ui.button("Güncellemeleri denetle", false);
        upd.setOnClickListener(v -> Updater.check(this, true));
        c5.addView(upd, ui.top(8));

        setContentView(sv[0]);

        loading = true;
        String eng = Prefs.engine(this);
        boolean gem = "gemini".equals(eng);
        rbGemini.setChecked(gem);
        rbGoogle.setChecked("google".equals(eng));
        rbOffline.setChecked("offline".equals(eng));
        geminiBox.setVisibility(gem ? View.VISIBLE : View.GONE);
        keyEt.setText(Prefs.key(this));
        modelEt.setText(Prefs.p(this).getString("model", ""));
        previewCb.setChecked(Prefs.preview(this));
        prefetchCb.setChecked(Prefs.prefetch(this));
        loading = false;

        rg.setOnCheckedChangeListener((g, id) -> {
            geminiBox.setVisibility(id == rbGemini.getId() ? View.VISIBLE : View.GONE);
            save();
        });
        previewCb.setOnCheckedChangeListener((b, on) -> save());
        prefetchCb.setOnCheckedChangeListener((b, on) -> save());
    }

    private CheckBox check(String s) {
        CheckBox c = new CheckBox(this);
        c.setText(s);
        c.setTextColor(Ui.TEXT);
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        return c;
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkModel();
        Updater.resumePending(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        save();
    }

    private void save() {
        if (loading || keyEt == null) return;
        Prefs.p(this).edit()
            .putString("engine", rbOffline.isChecked() ? "offline" : rbGoogle.isChecked() ? "google" : "gemini")
            .putString("key", keyEt.getText().toString().trim())
            .putString("model", modelEt.getText().toString().trim())
            .putBoolean("preview", previewCb.isChecked())
            .putBoolean("prefetch", prefetchCb.isChecked())
            .apply();
    }

    private void checkModel() {
        new Thread(() -> {
            boolean r = Ceviri.offlineReady();
            main.post(() -> {
                if (isFinishing()) return;
                modelStatus.setText(r ? "✓ İndirildi, internetsiz çalışır" : "İndirilmedi");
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
        String model = Prefs.model(this);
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
