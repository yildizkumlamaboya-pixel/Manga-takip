package com.yildiz.mangacevir;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 77;
    private static final int C_BG = 0xFF120F1A, C_CARD = 0xFF1E1A2B, C_ACCENT = 0xFF7C4DFF,
        C_TEXT = 0xFFECE8F5, C_SUB = 0xFFA79FBF, C_OK = 0xFF4CD08A, C_WARN = 0xFFFFB74D;

    private final Handler main = new Handler(Looper.getMainLooper());
    private float dp;
    private TextView overlayStatus, modelStatus, runStatus;
    private Button overlayBtn, modelBtn, startBtn;
    private RadioButton rbGemini, rbOffline;
    private EditText keyEt, modelEt;
    private LinearLayout geminiBox;
    private boolean modelReady = false;

    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        dp = getResources().getDisplayMetrics().density;
        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(C_BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = px(18);
        root.setPadding(p, px(26), p, px(30));
        scroll.addView(root);

        TextView title = text("Manga Çevirici", 26, C_TEXT, true);
        root.addView(title);
        TextView sub = text("Yabancı sitelerdeki manga baloncuklarındaki yazıyı siler, yerine Türkçesini yazar.", 14, C_SUB, false);
        sub.setPadding(0, px(4), 0, px(14));
        root.addView(sub);

        // 1) izin
        LinearLayout c1 = card(root, "1 · Ekran üstü izni");
        overlayStatus = text("", 14, C_SUB, false);
        c1.addView(overlayStatus);
        overlayBtn = button("İzin ver", false);
        overlayBtn.setOnClickListener(v -> openOverlaySettings());
        c1.addView(overlayBtn, lpTop(8));

        // 2) motor
        LinearLayout c2 = card(root, "2 · Çeviri motoru");
        RadioGroup rg = new RadioGroup(this);
        rbGemini = radio("Gemini – en kaliteli (internet gerekir)");
        rbOffline = radio("Çevrimdışı – internetsiz, daha kaba");
        rbGemini.setId(View.generateViewId());
        rbOffline.setId(View.generateViewId());
        rg.addView(rbGemini);
        rg.addView(rbOffline);
        c2.addView(rg);

        geminiBox = new LinearLayout(this);
        geminiBox.setOrientation(LinearLayout.VERTICAL);
        keyEt = edit("Gemini API anahtarı", true);
        geminiBox.addView(keyEt, lpTop(8));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button getKey = button("Anahtar al", false);
        getKey.setOnClickListener(v -> openUrl("https://aistudio.google.com/apikey"));
        Button test = button("Dene", false);
        test.setOnClickListener(v -> testKey());
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, -2, 1f);
        row.addView(getKey, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, -2, 1f);
        half2.leftMargin = px(8);
        row.addView(test, half2);
        geminiBox.addView(row, lpTop(8));
        modelEt = edit("Model (boşsa " + Prefs.DEFAULT_MODEL + ")", false);
        geminiBox.addView(modelEt, lpTop(8));
        TextView gNote = text("Japonca, Korece, Çince ham sayfaları da çevirir. Gemini çalışmazsa çevrimdışı paket inmişse ona geçer.", 12, C_SUB, false);
        geminiBox.addView(gNote, lpTop(6));
        c2.addView(geminiBox);

        TextView offT = text("Çevrimdışı dil paketi", 15, C_TEXT, true);
        c2.addView(offT, lpTop(14));
        modelStatus = text("Kontrol ediliyor…", 14, C_SUB, false);
        c2.addView(modelStatus);
        modelBtn = button("İndir (yaklaşık 30 MB)", false);
        modelBtn.setOnClickListener(v -> downloadModel(null));
        c2.addView(modelBtn, lpTop(8));
        TextView oNote = text("Çevrimdışı mod Latin harfli (İngilizce) yazıları okur.", 12, C_SUB, false);
        c2.addView(oNote, lpTop(6));

        rg.setOnCheckedChangeListener((g, id) -> {
            geminiBox.setVisibility(id == rbGemini.getId() ? View.VISIBLE : View.GONE);
            save();
        });

        // 3) başlat
        startBtn = button("BAŞLAT", true);
        startBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        startBtn.setOnClickListener(v -> {
            if (OverlayService.running) {
                stopService(new Intent(this, OverlayService.class));
                main.postDelayed(this::refresh, 300);
            } else {
                start();
            }
        });
        LinearLayout.LayoutParams big = new LinearLayout.LayoutParams(-1, px(58));
        big.topMargin = px(18);
        root.addView(startBtn, big);
        runStatus = text("", 13, C_SUB, false);
        runStatus.setGravity(Gravity.CENTER);
        root.addView(runStatus, lpTop(6));

        LinearLayout c4 = card(root, "Nasıl kullanılır");
        c4.addView(text(
            "• BAŞLAT'a bas, ekran paylaşımında \"Tüm ekran\"ı seç.\n"
          + "• Chrome'da manga sayfasını aç, ekrandaki mor ÇEVİR düğmesine dokun.\n"
          + "• İngilizce yazı silinir, Türkçesi baloncuğa yazılır.\n"
          + "• Baloncuğa dokun: aslını gör. Boş yere ya da KAPAT'a dokun: çeviri kapanır, sayfayı kaydırabilirsin.\n"
          + "• Düğmeyi sürükleyerek yerini değiştir; uzun basınca uygulama kapanır.", 14, C_SUB, false));

        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        TextView ver = text("Sürüm " + Updater.installedName(this), 13, C_SUB, false);
        foot.addView(ver, new LinearLayout.LayoutParams(0, -2, 1f));
        Button upd = button("Güncellemeleri denetle", false);
        upd.setOnClickListener(v -> Updater.check(this, true));
        foot.addView(upd);
        root.addView(foot, lpTop(18));

        setContentView(scroll);

        // kayıtlı ayarlar
        boolean gem = "gemini".equals(Prefs.engine(this));
        rbGemini.setChecked(gem);
        rbOffline.setChecked(!gem);
        geminiBox.setVisibility(gem ? View.VISIBLE : View.GONE);
        keyEt.setText(Prefs.key(this));
        modelEt.setText(Prefs.p(this).getString("model", ""));

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 5);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        checkModel();
        Updater.autoCheck(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        save();
    }

    private void save() {
        if (keyEt == null) return;
        Prefs.p(this).edit()
            .putString("engine", rbOffline.isChecked() ? "offline" : "gemini")
            .putString("key", keyEt.getText().toString().trim())
            .putString("model", modelEt.getText().toString().trim())
            .apply();
    }

    private void refresh() {
        boolean ok = Settings.canDrawOverlays(this);
        overlayStatus.setText(ok ? "✓ İzin verildi" : "Düğmenin diğer uygulamaların üstünde görünmesi için gerekli.");
        overlayStatus.setTextColor(ok ? C_OK : C_WARN);
        overlayBtn.setVisibility(ok ? View.GONE : View.VISIBLE);
        boolean run = OverlayService.running;
        startBtn.setText(run ? "DURDUR" : "BAŞLAT");
        ((GradientDrawable) startBtn.getBackground()).setColor(run ? 0xFF5A2E3E : C_ACCENT);
        runStatus.setText(run ? "Çalışıyor – ekrandaki ÇEVİR düğmesini kullan." : "");
    }

    private void checkModel() {
        new Thread(() -> {
            boolean r = Ceviri.offlineReady();
            main.post(() -> {
                modelReady = r;
                modelStatus.setText(r ? "✓ İndirildi, internetsiz çalışır" : "İndirilmedi");
                modelStatus.setTextColor(r ? C_OK : C_SUB);
                modelBtn.setVisibility(r ? View.GONE : View.VISIBLE);
            });
        }).start();
    }

    private void downloadModel(Runnable then) {
        ProgressBar bar = new ProgressBar(this);
        bar.setPadding(0, px(16), 0, px(16));
        AlertDialog d = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("Türkçe paket indiriliyor")
            .setView(bar)
            .setCancelable(false)
            .show();
        new Thread(() -> {
            String err = null;
            try { Ceviri.downloadOffline(); } catch (Exception e) { err = e.getMessage(); }
            final String fe = err;
            main.post(() -> {
                try { d.dismiss(); } catch (Exception ignored) { }
                if (isFinishing()) return;
                checkModel();
                if (fe != null) {
                    Toast.makeText(this, "İndirilemedi: " + fe, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Paket hazır ✓", Toast.LENGTH_SHORT).show();
                    if (then != null) then.run();
                }
            });
        }).start();
    }

    private void testKey() {
        save();
        String key = Prefs.key(this);
        if (key.isEmpty()) { Toast.makeText(this, "Önce anahtarı yapıştır.", Toast.LENGTH_SHORT).show(); return; }
        String model = Prefs.model(this);
        Toast.makeText(this, "Deneniyor…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            try { msg = "✓ Çalışıyor: " + Ceviri.testKey(key, model); }
            catch (Exception e) { msg = "Olmadı: " + e.getMessage(); }
            final String fm = msg;
            main.post(() -> {
                if (isFinishing()) return;
                new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                    .setTitle("Gemini testi").setMessage(fm).setPositiveButton("Tamam", null).show();
            });
        }).start();
    }

    private void start() {
        save();
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Önce ekran üstü iznini ver.", Toast.LENGTH_LONG).show();
            openOverlaySettings();
            return;
        }
        boolean offline = rbOffline.isChecked();
        if (!offline && Prefs.key(this).isEmpty()) {
            Toast.makeText(this, "Gemini anahtarını gir ya da Çevrimdışı'nı seç.", Toast.LENGTH_LONG).show();
            keyEt.requestFocus();
            return;
        }
        if (offline && !modelReady) {
            downloadModel(this::askCapture);
            return;
        }
        askCapture();
    }

    private void askCapture() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        Intent i = Build.VERSION.SDK_INT >= 34
            ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            : mpm.createScreenCaptureIntent();
        try {
            startActivityForResult(i, REQ_CAPTURE);
        } catch (Exception e) {
            Toast.makeText(this, "Ekran paylaşımı açılamadı: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) {
            Toast.makeText(this, "Ekran paylaşımına izin verilmedi.", Toast.LENGTH_LONG).show();
            return;
        }
        Intent s = new Intent(this, OverlayService.class).putExtra("code", res).putExtra("data", data);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s); else startService(s);
        Toast.makeText(this, "Hazır! Manga sayfasına dön ve ÇEVİR'e dokun.", Toast.LENGTH_LONG).show();
        main.postDelayed(() -> { refresh(); moveTaskToBack(true); }, 600);
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
        }
    }

    private void openUrl(String u) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u))); } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ görünüm yardımcıları

    private int px(float v) { return Math.round(v * dp); }

    private LinearLayout.LayoutParams lpTop(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = px(top);
        return lp;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    private LinearLayout card(LinearLayout root, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(px(16), px(14), px(16), px(16));
        GradientDrawable d = new GradientDrawable();
        d.setColor(C_CARD);
        d.setCornerRadius(px(14));
        c.setBackground(d);
        TextView t = text(title, 16, C_TEXT, true);
        t.setPadding(0, 0, 0, px(6));
        c.addView(t);
        root.addView(c, lpTop(12));
        return c;
    }

    private Button button(String s, boolean primary) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable d = new GradientDrawable();
        d.setColor(primary ? C_ACCENT : 0xFF2E2842);
        d.setCornerRadius(px(12));
        b.setBackground(d);
        b.setPadding(px(12), px(10), px(12), px(10));
        return b;
    }

    private RadioButton radio(String s) {
        RadioButton r = new RadioButton(this);
        r.setText(s);
        r.setTextColor(C_TEXT);
        r.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        r.setPadding(px(6), px(8), 0, px(8));
        return r;
    }

    private EditText edit(String hint, boolean secret) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF6E6787);
        e.setTextColor(C_TEXT);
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
}
