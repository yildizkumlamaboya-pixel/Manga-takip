package com.yildiz.mangacevir;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ekranda duran "ÇEVİR" düğmesi. Basınca ekranın görüntüsünü alır, çevirir ve sonucu
 * ekranın üstüne çizer. Uzun basınca kapanır.
 */
public class OverlayService extends Service {
    static final String ACTION_STOP = "com.yildiz.mangacevir.STOP";
    static volatile boolean running = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private WindowManager wm;
    private MediaProjection mp;
    private VirtualDisplay vd;
    private volatile ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private Image held; // yalnızca bg iş parçacığında kullanılır
    private int W, H, dpi;
    private float dp;

    private TextView bubble;
    private WindowManager.LayoutParams bp;
    private ResultView result;
    private boolean busy = false;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        dp = getResources().getDisplayMetrics().density;
    }

    @Override
    @SuppressWarnings("deprecation")
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startFg();
        if (mp == null) {
            Intent data = null;
            int code = 0;
            if (intent != null) {
                code = intent.getIntExtra("code", 0);
                data = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra("data", Intent.class) : intent.getParcelableExtra("data");
            }
            if (data == null) { stopSelf(); return START_NOT_STICKY; }
            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                mp = mpm.getMediaProjection(code, data);
            } catch (Exception e) {
                mp = null;
            }
            if (mp == null) {
                Toast.makeText(this, "Ekran izni alınamadı, tekrar başlat.", Toast.LENGTH_LONG).show();
                stopSelf();
                return START_NOT_STICKY;
            }
            mp.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { main.post(OverlayService.this::stopSelf); }
            }, main);
            try {
                setupCapture();
                showBubble();
            } catch (Exception e) {
                Toast.makeText(this, "Başlatılamadı: " + e.getMessage(), Toast.LENGTH_LONG).show();
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        running = true;
        return START_NOT_STICKY;
    }

    private void startFg() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("cevirici", "Manga Çevirici", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent stop = PendingIntent.getService(this, 1,
            new Intent(this, OverlayService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 2,
            new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "cevirici") : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Manga Çevirici açık")
            .setContentText("Çevirmek için ekrandaki ÇEVİR düğmesine dokun")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder((Icon) null, "Kapat", stop).build());
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, n);
    }

    // ------------------------------------------------------------------ ekran yakalama

    @SuppressWarnings("deprecation")
    private void measure() {
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        W = dm.widthPixels;
        H = dm.heightPixels;
        dpi = dm.densityDpi;
    }

    private void setupCapture() {
        thread = new HandlerThread("ekran");
        thread.start();
        bg = new Handler(thread.getLooper());
        measure();
        ImageReader r = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3);
        r.setOnImageAvailableListener(this::onFrame, bg);
        reader = r;
        vd = mp.createVirtualDisplay("manga-cevirici", W, H, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.getSurface(), null, bg);
    }

    /** Her yeni karede en sonuncuyu elde tutar (bg iş parçacığı). */
    private void onFrame(ImageReader r) {
        Image img;
        try { img = r.acquireLatestImage(); } catch (Exception e) { return; }
        if (img == null) return;
        if (r != reader) { img.close(); return; }
        if (held != null) held.close();
        held = img;
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (vd == null) return;
        int ow = W, oh = H;
        measure();
        if (ow == W && oh == H) return;
        closeResult();
        final ImageReader old = reader;
        ImageReader nr = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3);
        nr.setOnImageAvailableListener(this::onFrame, bg);
        reader = nr;
        vd.resize(W, H, dpi);
        vd.setSurface(nr.getSurface());
        bg.post(() -> {
            if (held != null) { held.close(); held = null; }
            old.close();
        });
        if (bubble != null) {
            int size = bubbleSize();
            bp.x = Math.min(bp.x, W - size);
            bp.y = Math.min(bp.y, H - size);
            try { wm.updateViewLayout(bubble, bp); } catch (Exception ignored) { }
        }
    }

    private static Bitmap toBitmap(Image img) {
        Image.Plane p = img.getPlanes()[0];
        ByteBuffer buf = p.getBuffer();
        int ps = p.getPixelStride(), rs = p.getRowStride();
        int w = img.getWidth(), h = img.getHeight();
        int rowW = rs / ps;
        ByteBuffer src = buf;
        if (buf.remaining() < rs * h) {
            ByteBuffer big = ByteBuffer.allocate(rs * h);
            big.put(buf);
            big.rewind();
            src = big;
        }
        Bitmap full = Bitmap.createBitmap(rowW, h, Bitmap.Config.ARGB_8888);
        full.copyPixelsFromBuffer(src);
        if (rowW == w) return full;
        Bitmap out = Bitmap.createBitmap(full, 0, 0, w, h);
        full.recycle();
        return out;
    }

    // ------------------------------------------------------------------ düğme

    private int overlayType() {
        return Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;
    }

    private int bubbleSize() { return Math.round(58 * dp); }

    private void showBubble() {
        int size = bubbleSize();
        bubble = new TextView(this);
        bubble.setGravity(Gravity.CENTER);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        bubble.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bubble.setText("ÇEVİR");
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0xE67C4DFF);
        d.setStroke(Math.round(2 * dp), Color.WHITE);
        bubble.setBackground(d);
        bubble.setElevation(6 * dp);

        bp = new WindowManager.LayoutParams(size, size, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT);
        bp.gravity = Gravity.TOP | Gravity.START;
        bp.x = Prefs.p(this).getInt("bx", W - size - Math.round(6 * dp));
        bp.y = Prefs.p(this).getInt("by", H / 3);
        bp.x = Math.max(0, Math.min(bp.x, W - size));
        bp.y = Math.max(0, Math.min(bp.y, H - size));
        bubble.setOnTouchListener(new Drag());
        wm.addView(bubble, bp);
    }

    private final class Drag implements View.OnTouchListener {
        private float rx, ry;
        private int sx, sy;
        private boolean moved, longFired;
        private final int slop = ViewConfiguration.get(OverlayService.this).getScaledTouchSlop();
        private final Runnable longPress = () -> {
            longFired = true;
            vibrate();
            Toast.makeText(OverlayService.this, "Manga Çevirici kapatıldı", Toast.LENGTH_SHORT).show();
            stopSelf();
        };

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    rx = e.getRawX(); ry = e.getRawY();
                    sx = bp.x; sy = bp.y;
                    moved = false; longFired = false;
                    main.postDelayed(longPress, 800);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float mx = e.getRawX() - rx, my = e.getRawY() - ry;
                    if (!moved && Math.hypot(mx, my) > slop) {
                        moved = true;
                        main.removeCallbacks(longPress);
                    }
                    if (moved) {
                        bp.x = Math.max(0, Math.min((int) (sx + mx), W - bubbleSize()));
                        bp.y = Math.max(0, Math.min((int) (sy + my), H - bubbleSize()));
                        try { wm.updateViewLayout(bubble, bp); } catch (Exception ignored) { }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    main.removeCallbacks(longPress);
                    if (longFired) return true;
                    if (moved) {
                        // en yakın kenara yapış
                        int size = bubbleSize();
                        bp.x = (bp.x + size / 2 < W / 2) ? 0 : W - size;
                        try { wm.updateViewLayout(bubble, bp); } catch (Exception ignored) { }
                        Prefs.p(OverlayService.this).edit().putInt("bx", bp.x).putInt("by", bp.y).apply();
                    } else {
                        onTap();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    main.removeCallbacks(longPress);
                    return true;
                default:
                    return false;
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void vibrate() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null) return;
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(40);
        } catch (Exception ignored) { }
    }

    private void setBusy(boolean b, String label) {
        busy = b;
        if (bubble == null) return;
        bubble.setText(label);
        bubble.setAlpha(b ? 0.75f : 1f);
    }

    private void onTap() {
        if (result != null) { closeResult(); return; }
        if (busy) return;
        setBusy(true, "…");
        // düğme ekran görüntüsüne girmesin
        bubble.setVisibility(View.INVISIBLE);
        main.postDelayed(() -> bg.post(this::grab), 260);
    }

    private void grab() {
        Image img = held;
        held = null;
        Bitmap shot = null;
        if (img != null) {
            try { shot = toBitmap(img); } catch (Throwable ignored) { }
            finally { img.close(); }
        }
        final Bitmap fs = shot;
        main.post(() -> {
            if (bubble == null) { if (fs != null) fs.recycle(); return; }
            bubble.setVisibility(View.VISIBLE);
            if (fs == null) {
                setBusy(false, "ÇEVİR");
                Toast.makeText(this, "Ekran görüntüsü alınamadı. Sayfayı biraz kaydırıp tekrar dene.", Toast.LENGTH_LONG).show();
                return;
            }
            worker.execute(() -> process(fs));
        });
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : Math.round(24 * dp);
    }

    private void process(Bitmap shot) {
        try {
            Ceviri.Result r = Ceviri.run(this, shot, statusBarHeight(),
                msg -> main.post(() -> { if (bubble != null) bubble.setText(msg); }));
            main.post(() -> {
                setBusy(false, "ÇEVİR");
                if (r.note != null) Toast.makeText(this, r.note, Toast.LENGTH_LONG).show();
                if (r.blocks.isEmpty()) {
                    Toast.makeText(this, "Çevrilecek yazı bulunamadı.", Toast.LENGTH_SHORT).show();
                } else {
                    showResult(r);
                }
            });
        } catch (Throwable e) {
            String m = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            main.post(() -> {
                setBusy(false, "ÇEVİR");
                Toast.makeText(this, m, Toast.LENGTH_LONG).show();
            });
        } finally {
            shot.recycle();
        }
    }

    // ------------------------------------------------------------------ sonuç katmanı

    private void showResult(Ceviri.Result r) {
        if (bubble == null) return;
        closeResult();
        result = new ResultView(this, r.blocks, this::closeResult);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(W, H, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        wm.addView(result, lp);
        // düğme katmanın üstünde kalsın
        try { wm.removeView(bubble); wm.addView(bubble, bp); } catch (Exception ignored) { }
        bubble.setText("KAPAT");
        if (!Prefs.p(this).getBoolean("ipucu", false)) {
            Prefs.p(this).edit().putBoolean("ipucu", true).apply();
            Toast.makeText(this, "Baloncuğa dokun: aslını gör. Boş yere dokun: kapat.", Toast.LENGTH_LONG).show();
        }
    }

    private void closeResult() {
        if (result != null) {
            try { wm.removeView(result); } catch (Exception ignored) { }
            result = null;
        }
        if (bubble != null && !busy) bubble.setText("ÇEVİR");
    }

    @Override
    public void onDestroy() {
        running = false;
        closeResult();
        if (bubble != null) {
            try { wm.removeView(bubble); } catch (Exception ignored) { }
            bubble = null;
        }
        try { if (vd != null) vd.release(); } catch (Exception ignored) { }
        vd = null;
        MediaProjection p = mp;
        mp = null;
        try { if (p != null) p.stop(); } catch (Exception ignored) { }
        if (bg != null) {
            final ImageReader r = reader;
            bg.post(() -> {
                if (held != null) { held.close(); held = null; }
                if (r != null) r.close();
            });
        }
        if (thread != null) thread.quitSafely();
        worker.shutdownNow();
        super.onDestroy();
    }
}
