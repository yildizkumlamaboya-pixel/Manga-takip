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
import android.graphics.Rect;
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
import android.os.SystemClock;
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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ekranda duran düğme + çeviri motoru.
 * OTOMATİK mod (erişilebilirlik açıksa): sayfa kaydırılınca çeviri gizlenir, sayfa durunca
 * kendiliğinden yeniden çevrilir. Daha önce çevrilen baloncuklar hafızadan anında gelir.
 * ELLE mod: düğmeye her basışta bir kez çevirir.
 */
public class OverlayService extends Service {
    static final String ACTION_STOP = "com.yildiz.mangacevir.STOP";
    static volatile boolean running = false;
    private static volatile OverlayService self;

    // sayfa değişimi eşikleri (0-255 arası ortalama parlaklık farkı)
    private static final float MOVE_T = 1.2f;    // ekran hâlâ oynuyor mu
    private static final float SCROLL_T = 4.0f;  // çeviri gösterilirken sayfa kaydı mı
    private static final float SAME_T = 2.0f;    // zaten çevrilmiş görüntü mü
    private static final long SETTLE_MS = 280;   // durduktan sonra bu kadar bekle

    private static final int ST_IDLE = 0, ST_BUSY = 1, ST_SHOWN = 2;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile long busySince = 0;
    private WindowManager wm;
    private MediaProjection mp;
    private VirtualDisplay vd;
    private volatile ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private float dp;
    private volatile int W, H, dpi;

    // ---- bg iş parçacığına ait durum
    private Image held;
    private byte[] prevSig, refSig, translatedSig;
    private volatile byte[] lastSig;
    private long lastChange, ignoreUntil;
    private volatile int state = ST_IDLE;
    private volatile boolean auto = false;

    // ---- ana iş parçacığı
    private TextView bubble;
    private WindowManager.LayoutParams bp;
    private ResultView result;
    private WindowManager resultWm;
    private boolean manualBusy = false;
    private int pfDone = 0, pfTotal = 0; // önceden çeviri ilerlemesi
    private String lastErr;
    private long lastErrAt;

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
            self = this;
            running = true;
            // son çare yedek: çevrimdışı paket Wi-Fi'deyken arka planda insin
            Thread dl = new Thread(Ceviri::downloadOfflineQuietly, "paket");
            dl.setPriority(Thread.MIN_PRIORITY);
            dl.start();
            if (MangaAccess.inst != null) setAuto(true);
            else Toast.makeText(this, "Otomatik çeviri için uygulamadan Erişilebilirlik iznini aç. Şimdilik ÇEVİR'e bastıkça çevirir.", Toast.LENGTH_LONG).show();
        }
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
            .setContentText("Düğmeye dokun: otomatik çeviri aç/kapat · Uzun bas: kapat")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder((Icon) null, "Kapat", stop).build());
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, n);
    }

    // ------------------------------------------------------------------ dışarıdan gelen haberler

    /** Erişilebilirlik: sayfa kaydırıldı. */
    static void onScrollHint() {
        OverlayService s = self;
        if (s == null || !s.auto) return;
        s.main.post(() -> {
            if (s.state == ST_SHOWN) s.hideForScroll();
        });
    }

    /** Erişilebilirlik: tarayıcıda yeni bir sayfa açıldı → bölümü önceden çevir. */
    static void onUrl(String url) {
        OverlayService s = self;
        if (s == null) return;
        s.main.post(() -> s.startPrefetch(url));
    }

    private void startPrefetch(String url) {
        if (!auto || url == null || !Prefs.prefetch(this) || bubble == null) return;
        Kayit.add("Sayfa: " + url);
        Prefetcher.start(this, url, W, new Prefetcher.Listener() {
            @Override public void progress(int done, int total) {
                main.post(() -> { pfDone = done; pfTotal = total; updateBubbleLook(); });
            }

            @Override public void finished(String message) {
                main.post(() -> {
                    pfDone = 0; pfTotal = 0;
                    updateBubbleLook();
                    if (message != null && bubble != null) Toast.makeText(OverlayService.this, message, Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    /** Erişilebilirlik açıldı/kapandı. */
    static void onAccessChanged() {
        OverlayService s = self;
        if (s == null) return;
        s.main.post(() -> {
            boolean on = MangaAccess.inst != null;
            if (on && !s.auto) s.setAuto(true);
            if (!on && s.auto) s.setAuto(false);
        });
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
        bg.post(tick);
    }

    /** Ekranın küçük bir parmak izi: 36x72 noktanın parlaklığı. */
    private static byte[] signature(Image img) {
        Image.Plane p = img.getPlanes()[0];
        ByteBuffer buf = p.getBuffer();
        int ps = p.getPixelStride(), rs = p.getRowStride();
        int w = img.getWidth(), h = img.getHeight();
        final int cols = 36, rows = 72;
        byte[] s = new byte[cols * rows];
        int lim = buf.limit();
        for (int j = 0; j < rows; j++) {
            int y = (int) ((j + 0.5f) * h / rows);
            for (int i = 0; i < cols; i++) {
                int x = (int) ((i + 0.5f) * w / cols);
                int o = y * rs + x * ps;
                if (o + 2 >= lim) continue;
                int r = buf.get(o) & 0xFF, g = buf.get(o + 1) & 0xFF, b = buf.get(o + 2) & 0xFF;
                s[j * cols + i] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
            }
        }
        return s;
    }

    private static float diff(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return 255f;
        long sum = 0;
        for (int i = 0; i < a.length; i++) sum += Math.abs((a[i] & 0xFF) - (b[i] & 0xFF));
        return sum / (float) a.length;
    }

    /** Her yeni karede (bg iş parçacığı). Kareler sadece ekran değiştiğinde gelir. */
    private void onFrame(ImageReader r) {
        Image img;
        try { img = r.acquireLatestImage(); } catch (Exception e) { return; }
        if (img == null) return;
        if (r != reader) { img.close(); return; }
        byte[] sig;
        try { sig = signature(img); } catch (Exception e) { img.close(); return; }
        long now = SystemClock.uptimeMillis();
        if (diff(sig, prevSig) > MOVE_T) lastChange = now;
        prevSig = sig;
        lastSig = sig;
        if (held != null) held.close();
        held = img;

        if (auto && state == ST_SHOWN && now >= ignoreUntil) {
            if (refSig == null) refSig = sig;
            else if (diff(sig, refSig) > SCROLL_T) {
                lastChange = now;
                main.post(() -> { if (state == ST_SHOWN) hideForScroll(); });
            }
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try { autoTick(); } catch (Exception ignored) { }
            if (bg != null) bg.postDelayed(this, 100);
        }
    };

    /** bg iş parçacığı: sayfa durduysa ve henüz çevrilmediyse çevir. */
    private void autoTick() {
        if (!auto) return;
        long now = SystemClock.uptimeMillis();
        if (state == ST_BUSY && now - busySince > 40000) {
            // bir şey takıldı: sıfırla, yeni bir işçiyle devam et
            Kayit.add("Çeviri 40 sn'de bitmedi, sıfırlandı");
            ExecutorService old = worker;
            worker = Executors.newSingleThreadExecutor();
            old.shutdownNow();
            state = ST_IDLE;
            translatedSig = null;
            main.post(this::updateBubbleLook);
            return;
        }
        if (held == null) return;
        if (state == ST_SHOWN) {
            if (refSig == null && now >= ignoreUntil) refSig = lastSig;
            return;
        }
        if (state != ST_IDLE) return;
        if (now - lastChange < SETTLE_MS) return;
        if (translatedSig != null && diff(lastSig, translatedSig) < SAME_T) return;
        capture(true);
    }

    /** bg iş parçacığı: elde tutulan son kareyi alıp çeviriye gönderir. */
    private void capture(boolean autoMode) {
        Image img = held;
        held = null;
        // görüntü alındı: düğme hemen geri gelsin (çeviri sürerken de görünsün)
        if (!autoMode) main.post(() -> { if (bubble != null) bubble.setVisibility(View.VISIBLE); });
        if (img == null) {
            if (!autoMode) main.post(() -> manualDone("Ekran görüntüsü alınamadı. Sayfayı biraz kaydırıp tekrar dene."));
            return;
        }
        final byte[] sig = lastSig;
        Bitmap shot = null;
        try { shot = toBitmap(img); } catch (Throwable ignored) { }
        finally { img.close(); }
        if (shot == null) {
            if (!autoMode) main.post(() -> manualDone("Ekran görüntüsü alınamadı."));
            return;
        }
        state = ST_BUSY;
        busySince = SystemClock.uptimeMillis();
        translatedSig = sig;
        Kayit.add((autoMode ? "Otomatik" : "Elle") + " çeviri başladı");
        if (autoMode) main.post(this::updateBubbleLook);
        final Bitmap fs = shot;
        final Rect ex = bubbleRect();
        worker.execute(() -> process(fs, sig, ex, autoMode));
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (vd == null) return;
        int ow = W, oh = H;
        measure();
        if (ow == W && oh == H) return;
        removeResult();
        final ImageReader old = reader;
        ImageReader nr = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3);
        nr.setOnImageAvailableListener(this::onFrame, bg);
        reader = nr;
        vd.resize(W, H, dpi);
        vd.setSurface(nr.getSurface());
        bg.post(() -> {
            if (held != null) { held.close(); held = null; }
            prevSig = null; translatedSig = null; refSig = null;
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
        buf.rewind();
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

    // ------------------------------------------------------------------ çeviri

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : Math.round(24 * dp);
    }

    private Rect bubbleRect() {
        WindowManager.LayoutParams p = bp;
        if (p == null) return null;
        int s = bubbleSize();
        return new Rect(p.x, p.y, p.x + s, p.y + s);
    }

    private void process(Bitmap shot, byte[] sig, Rect exclude, boolean autoMode) {
        try {
            Ceviri.run(this, shot, statusBarHeight(), exclude, new Ceviri.Sink() {
                @Override public void progress(String msg) {
                    main.post(() -> {
                        if (bubble != null && (!autoMode || (state == ST_BUSY && !Prefetcher.running()))) bubble.setText(msg);
                    });
                }

                @Override public void show(List<Block> blocks, boolean last, String note) {
                    main.post(() -> display(blocks, sig, autoMode, note));
                }
            });
        } catch (Throwable e) {
            String m = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            Kayit.add("Hata: " + m);
            main.post(() -> {
                if (autoMode) {
                    // aynı hatayı sürekli gösterme
                    long now = SystemClock.uptimeMillis();
                    if (!m.equals(lastErr) || now - lastErrAt > 20000) {
                        Toast.makeText(this, m, Toast.LENGTH_LONG).show();
                        lastErr = m;
                        lastErrAt = now;
                    }
                } else {
                    manualDone(m);
                }
            });
        } finally {
            shot.recycle();
            Handler h = bg;
            if (h != null) h.post(() -> {
                if (state == ST_BUSY) state = ST_IDLE;
                main.post(this::updateBubbleLook);
            });
            if (!autoMode) main.post(() -> { if (manualBusy) manualDone(null); });
        }
    }

    /** Ana iş parçacığı: sonucu ekrana koyar (önizleme ya da son hali). */
    private void display(List<Block> blocks, byte[] sig, boolean autoMode, String note) {
        if (bubble == null) return;
        if (note != null) Toast.makeText(this, note, Toast.LENGTH_SHORT).show();
        if (autoMode) {
            if (!auto) return;
            // çeviri gelene kadar sayfa kaydırıldıysa eski sonucu gösterme (hafızaya alındı, durunca anında gelir)
            if (state != ST_SHOWN && diff(lastSig, sig) > SCROLL_T) {
                Kayit.add("Sayfa kaydırıldı, eski sonuç atlandı (" + blocks.size() + " baloncuk hafızada)");
                return;
            }
        } else {
            manualDone(null);
        }
        if (blocks.isEmpty()) {
            if (!autoMode) Toast.makeText(this, "Çevrilecek yazı bulunamadı.", Toast.LENGTH_SHORT).show();
            return;
        }
        Kayit.add("Gösterildi: " + blocks.size() + " baloncuk");
        showResult(blocks, autoMode);
    }

    private void manualDone(String err) {
        manualBusy = false;
        if (bubble == null) return;
        bubble.setVisibility(View.VISIBLE);
        updateBubbleLook();
        if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------------ sonuç katmanı

    private void showResult(List<Block> blocks, boolean autoMode) {
        long now = SystemClock.uptimeMillis();
        if (result != null) {
            result.setBlocks(blocks);
        } else {
            MangaAccess acc = MangaAccess.inst;
            boolean trusted = acc != null;
            result = new ResultView(this, blocks, this::removeResult);
            int type;
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            if (trusted) {
                // güvenilir katman: dokunuşlar alttaki sayfaya geçer, sayfa kaydırılabilir
                type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
                flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                resultWm = (WindowManager) acc.getSystemService(Context.WINDOW_SERVICE);
            } else {
                type = overlayType();
                resultWm = wm;
            }
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(W, H, type, flags, PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 0;
            lp.y = 0;
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            try {
                resultWm.addView(result, lp);
            } catch (Exception e) {
                result = null;
                Toast.makeText(this, "Çeviri gösterilemedi: " + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            if (!trusted) {
                // düğme katmanın üstünde kalsın
                try { wm.removeViewImmediate(bubble); } catch (Exception ignored) { }
                ensureBubble();
                if (!Prefs.p(this).getBoolean("ipucu", false)) {
                    Prefs.p(this).edit().putBoolean("ipucu", true).apply();
                    Toast.makeText(this, "Baloncuğa dokun: aslını gör. Boş yere dokun: kapat.", Toast.LENGTH_LONG).show();
                }
            }
        }
        // katmanın kendi çizimi "sayfa kaydı" sanılmasın
        final long until = now + 350;
        state = ST_SHOWN;
        if (bg != null) bg.post(() -> { ignoreUntil = until; refSig = null; });
        updateBubbleLook();
    }

    /** Sayfa kaydırıldı: çeviriyi hemen gizle, durunca yeniden çevrilecek. */
    private void hideForScroll() {
        removeResult();
        if (bg != null) bg.post(() -> lastChange = SystemClock.uptimeMillis());
    }

    private void removeResult() {
        if (result != null) {
            try { resultWm.removeView(result); } catch (Exception ignored) { }
            result = null;
        }
        if (state == ST_SHOWN) state = ST_IDLE;
        updateBubbleLook();
    }

    // ------------------------------------------------------------------ düğme

    private int overlayType() {
        return Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;
    }

    private int bubbleSize() { return Math.round(54 * dp); }

    private void showBubble() {
        int size = bubbleSize();
        bubble = new TextView(this);
        bubble.setGravity(Gravity.CENTER);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        bubble.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bubble.setElevation(6 * dp);

        bp = new WindowManager.LayoutParams(size, size, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT);
        bp.gravity = Gravity.TOP | Gravity.START;
        bp.x = Prefs.p(this).getInt("bx", W - size);
        bp.y = Prefs.p(this).getInt("by", H / 3);
        bp.x = Math.max(0, Math.min(bp.x, W - size));
        bp.y = Math.max(0, Math.min(bp.y, H - size));
        bubble.setOnTouchListener(new Drag());
        updateBubbleLook();
        wm.addView(bubble, bp);
        main.postDelayed(watchdog, 1000);
    }

    private long hiddenAt = 0, manualAt = 0;

    /** Düğme pencereden düştüyse geri ekler, uzun süre gizli kaldıysa gösterir. */
    private void ensureBubble() {
        if (bubble == null || bp == null) return;
        if (!bubble.isAttachedToWindow() && bubble.getParent() == null) {
            try { wm.addView(bubble, bp); } catch (Exception e) {
                try { wm.removeViewImmediate(bubble); } catch (Exception ignored) { }
                try { wm.addView(bubble, bp); } catch (Exception ignored) { }
            }
        }
        long now = SystemClock.uptimeMillis();
        if (bubble.getVisibility() != View.VISIBLE && now - hiddenAt > 1200) bubble.setVisibility(View.VISIBLE);
        // elle çeviri 90 sn'den uzun sürdüyse kilidi aç
        if (manualBusy && now - manualAt > 90000) { manualBusy = false; updateBubbleLook(); }
    }

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (bubble == null) return;
            ensureBubble();
            main.postDelayed(this, 1000);
        }
    };

    private void updateBubbleLook() {
        if (bubble == null) return;
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setStroke(Math.round(2 * dp), Color.WHITE);
        if (manualBusy) {
            d.setColor(0xCC7C4DFF);
        } else if (auto) {
            d.setColor(0xCC1FA463);
            if (pfTotal > 0 && Prefetcher.running()) bubble.setText("%" + (pfDone * 100 / pfTotal));
            else bubble.setText(state == ST_BUSY ? "…" : "OTO");
        } else {
            d.setColor(0xE67C4DFF);
            bubble.setText(result != null ? "KAPAT" : "ÇEVİR");
        }
        bubble.setBackground(d);
        // otomatik modda düğme yarı saydam: okumayı engellemesin
        bubble.setAlpha(auto ? 0.8f : 1f);
    }

    private void setAuto(boolean on) {
        auto = on;
        if (!on) {
            removeResult();
            Prefetcher.cancel();
            pfTotal = 0;
        } else if (MangaAccess.lastUrl != null) {
            main.post(() -> startPrefetch(MangaAccess.lastUrl));
        }
        // düğmenin görünümü değişince yeni bir kare gelir; durgun sayfa da hemen çevrilir
        if (bg != null) bg.post(() -> { translatedSig = null; lastChange = 0; });
        updateBubbleLook();
    }

    private void onTap() {
        if (MangaAccess.inst != null) {
            setAuto(!auto);
            Toast.makeText(this, auto ? "Otomatik çeviri açık" : "Otomatik çeviri kapalı", Toast.LENGTH_SHORT).show();
            return;
        }
        // elle mod
        if (result != null) { removeResult(); return; }
        if (manualBusy) return;
        manualBusy = true;
        manualAt = SystemClock.uptimeMillis();
        hiddenAt = manualAt;
        bubble.setText("…");
        updateBubbleLook();
        // düğme ekran görüntüsüne girmesin
        bubble.setVisibility(View.INVISIBLE);
        main.postDelayed(() -> bg.post(() -> capture(false)), 260);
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

    @Override
    public void onDestroy() {
        running = false;
        if (self == this) self = null;
        Prefetcher.cancel();
        auto = false;
        removeResult();
        main.removeCallbacks(watchdog);
        if (bubble != null) {
            try { wm.removeViewImmediate(bubble); } catch (Exception ignored) { }
            bubble = null;
        }
        try { if (vd != null) vd.release(); } catch (Exception ignored) { }
        vd = null;
        MediaProjection p = mp;
        mp = null;
        try { if (p != null) p.stop(); } catch (Exception ignored) { }
        if (bg != null) {
            final ImageReader r = reader;
            final Handler h = bg;
            h.removeCallbacks(tick);
            h.post(() -> {
                if (held != null) { held.close(); held = null; }
                if (r != null) r.close();
            });
            bg = null;
        }
        if (thread != null) thread.quitSafely();
        worker.shutdownNow();
        super.onDestroy();
    }
}
