package com.yildiz.mangacevir;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Ana ekran: izinlerin durumu, büyük BAŞLAT düğmesi, kısa kullanım. Ayrıntılar Ayarlar'da. */
public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 77;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Ui ui;
    private Ui.Row rOverlay, rAccess, rEngine;
    private Button startBtn;
    private TextView runStatus;

    @Override
    protected void onCreate(Bundle s) {
        super.onCreate(s);
        ui = new Ui(this);
        ScrollView[] sv = new ScrollView[1];
        LinearLayout root = ui.page(sv);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text("Manga Çevirici", 26, Ui.TEXT, true));
        titles.addView(ui.text("Baloncukları sayfanın üstünde Türkçeye çevirir", 13, Ui.SUB, false));
        head.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));
        Button gear = ui.button("⚙", false);
        gear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        gear.setPadding(0, 0, 0, 0);
        gear.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        head.addView(gear, new LinearLayout.LayoutParams(ui.px(50), ui.px(50)));
        root.addView(head);

        LinearLayout c = ui.card(root, "Hazırlık");
        rOverlay = ui.row(c, "Ekran üstü izni", "İzin ver");
        rOverlay.action.setOnClickListener(v -> openOverlaySettings());
        rAccess = ui.row(c, "Otomatik çeviri", "Aç");
        rAccess.action.setOnClickListener(v -> accessHelp());
        rEngine = ui.row(c, "Çeviri motoru", "Ayarlar");
        rEngine.action.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));

        startBtn = ui.button("BAŞLAT", true);
        startBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        startBtn.setOnClickListener(v -> {
            if (OverlayService.running) {
                stopService(new Intent(this, OverlayService.class));
                main.postDelayed(this::refresh, 300);
            } else {
                start();
            }
        });
        LinearLayout.LayoutParams big = new LinearLayout.LayoutParams(-1, ui.px(62));
        big.topMargin = ui.px(18);
        root.addView(startBtn, big);
        runStatus = ui.text("", 13, Ui.SUB, false);
        runStatus.setGravity(Gravity.CENTER);
        root.addView(runStatus, ui.top(8));

        LinearLayout h = ui.card(root, "Nasıl kullanılır");
        h.addView(ui.text(
            "1. BAŞLAT'a bas, ekran paylaşımında \"Tüm ekran\"ı seç.\n"
          + "2. Chrome'da bölümü aç ve normal oku. Yeşil OTO düğmesi çalıştığını gösterir.\n"
          + "3. Bölüm arka planda baştan sona çevrilir (düğmede yüzde görünür). Kaydırınca çeviri gizlenir, durunca hemen gelir.\n\n"
          + "Düğmeye dokun: otomatik çeviriyi aç/kapat · Sürükle: yerini değiştir · Uzun bas: kapat", 14, Ui.SUB, false));

        setContentView(sv[0]);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 5);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        Updater.autoCheck(this);
    }

    private void status(Ui.Row r, boolean ok, String okText, String badText, boolean hideAction) {
        r.sub.setText(ok ? "✓ " + okText : badText);
        r.sub.setTextColor(ok ? Ui.OK : Ui.WARN);
        r.action.setVisibility(ok && hideAction ? View.GONE : View.VISIBLE);
    }

    private void refresh() {
        status(rOverlay, Settings.canDrawOverlays(this), "Verildi", "Gerekli – düğmenin görünmesi için", true);
        status(rAccess, MangaAccess.enabled(this), "Açık – kaydırınca kendiliğinden çevirir",
            "Kapalı – her seferinde düğmeye basman gerekir", true);
        String eng = Prefs.engine(this);
        if ("gemini".equals(eng)) {
            boolean k = !Prefs.key(this).isEmpty();
            status(rEngine, true, k ? "Gemini (olmazsa Google Çeviri)" : "Google Çeviri (Gemini anahtarı girilmemiş)", "", false);
        } else if ("google".equals(eng)) {
            status(rEngine, true, "Google Çeviri", "", false);
        } else {
            status(rEngine, true, "Çevrimdışı", "", false);
        }

        boolean run = OverlayService.running;
        startBtn.setText(run ? "DURDUR" : "BAŞLAT");
        ((GradientDrawable) startBtn.getBackground()).setColor(run ? 0xFF5A2E3E : Ui.ACCENT);
        runStatus.setText(run ? "Çalışıyor – manga sayfasına dönebilirsin." : "");
    }

    private void start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Önce ekran üstü iznini ver.", Toast.LENGTH_LONG).show();
            openOverlaySettings();
            return;
        }
        boolean offline = "offline".equals(Prefs.engine(this));
        if ("gemini".equals(Prefs.engine(this)) && Prefs.key(this).isEmpty()) {
            Toast.makeText(this, "Gemini anahtarı yok: Google Çeviri kullanılacak.", Toast.LENGTH_SHORT).show();
        }
        if (offline) {
            ProgressBar bar = new ProgressBar(this);
            bar.setPadding(0, ui.px(16), 0, ui.px(16));
            AlertDialog d = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("Türkçe paket hazırlanıyor").setView(bar).setCancelable(false).show();
            new Thread(() -> {
                String err = null;
                try { if (!Ceviri.offlineReady()) Ceviri.downloadOffline(); } catch (Exception e) { err = e.getMessage(); }
                final String fe = err;
                main.post(() -> {
                    try { d.dismiss(); } catch (Exception ignored) { }
                    if (isFinishing()) return;
                    if (fe != null) Toast.makeText(this, "Paket indirilemedi: " + fe, Toast.LENGTH_LONG).show();
                    else askCapture();
                });
            }).start();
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
        Toast.makeText(this, "Hazır! Manga sayfasına dön.", Toast.LENGTH_LONG).show();
        main.postDelayed(() -> { refresh(); moveTaskToBack(true); }, 600);
    }

    private void accessHelp() {
        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("Otomatik çeviriyi aç")
            .setMessage("Açılan ekranda \"Yüklü uygulamalar\" (ya da \"İndirilen uygulamalar\") > Manga Çevirici'yi aç.\n\n"
                + "Gri/kilitli görünürse: Ayarlar > Uygulamalar > Manga Çevirici > sağ üstte ⋮ > \"Kısıtlanmış ayarlara izin ver\", sonra tekrar dene.\n\n"
                + "Bu izinle: çeviri açıkken sayfayı kaydırabilirsin, durunca kendiliğinden çevrilir ve açık bölüm önceden çevrilir. "
                + "Uygulama sadece tarayıcının adres çubuğunu ve kaydırmayı görür.")
            .setPositiveButton("Ayarlara git", (d, w) -> {
                try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); } catch (Exception ignored) { }
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
        }
    }
}
