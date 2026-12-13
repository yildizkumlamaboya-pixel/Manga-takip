package com.yildiz.mangacevir;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Açık bölümü arka planda baştan sona çevirir: bölüm resimlerini indirir, ekran genişliğine
 * ölçekleyip parça parça okur ve çevirileri hafızaya koyar. Kullanıcı kaydırdıkça baloncuklar
 * hafızadan anında gelir.
 */
final class Prefetcher {
    private Prefetcher() { }

    interface Listener {
        void progress(int done, int total);
        void finished(String message);
    }

    private static volatile Job current;
    private static final Set<String> DONE = Collections.synchronizedSet(new HashSet<>());

    static synchronized void start(Context c, String url, int screenW, Listener l) {
        Job j = current;
        if (j != null && j.url.equals(url) && j.isAlive()) return;
        if (DONE.contains(url)) { l.finished(null); return; }
        cancel();
        j = new Job(c.getApplicationContext(), url, screenW, l);
        current = j;
        j.start();
    }

    static synchronized void cancel() {
        Job j = current;
        current = null;
        if (j != null) j.interrupt();
    }

    static boolean running() {
        Job j = current;
        return j != null && j.isAlive();
    }

    private static final class Job extends Thread {
        final Context c;
        final String url;
        final int screenW;
        final Listener l;

        Job(Context c, String url, int screenW, Listener l) {
            super("onceden-ceviri");
            this.c = c;
            this.url = url;
            this.screenW = screenW;
            this.l = l;
            setPriority(Thread.MIN_PRIORITY);
        }

        private boolean alive() { return current == this && !isInterrupted(); }

        @Override
        public void run() {
            List<String> imgs;
            try {
                imgs = PageImages.find(c, url, 30000);
            } catch (Exception e) {
                Kayit.add("Önceden çeviri: sayfa okunamadı (" + e.getMessage() + ")");
                if (alive()) l.finished(null); // manga sayfası değilse sessizce geç
                return;
            }
            if (!alive()) return;
            Kayit.add("Önceden çeviri: " + imgs.size() + " resim bulundu");
            if (imgs.isEmpty()) { l.finished(null); return; }

            final int total = imgs.size();
            AtomicInteger next = new AtomicInteger(0), done = new AtomicInteger(0), failed = new AtomicInteger(0);
            final String[] lastErr = {null};
            l.progress(0, total);
            // iki iş parçacığı: biri indirirken diğeri çevirir
            List<Thread> ws = new ArrayList<>();
            for (int k = 0; k < 2; k++) {
                Thread t = new Thread(() -> {
                    int i;
                    while (alive() && (i = next.getAndIncrement()) < total) {
                        try {
                            processImage(imgs.get(i));
                        } catch (InterruptedException ie) {
                            return;
                        } catch (Exception e) {
                            Kayit.add("Önceden çeviri resim hatası: " + e.getMessage());
                            failed.incrementAndGet();
                            lastErr[0] = e.getMessage();
                        }
                        if (alive()) l.progress(done.incrementAndGet(), total);
                    }
                }, "onceden-" + k);
                t.setPriority(Thread.MIN_PRIORITY);
                ws.add(t);
                t.start();
            }
            for (Thread t : ws) {
                try { t.join(); } catch (InterruptedException e) {
                    for (Thread x : ws) x.interrupt();
                    return;
                }
            }
            if (!alive()) return;
            if (failed.get() < total) DONE.add(url);
            String msg = failed.get() == 0 ? "Bölüm çevrildi ✓"
                : failed.get() >= total ? "Bölüm önceden çevrilemedi" + (lastErr[0] != null ? ": " + lastErr[0] : "")
                : "Bölüm çevrildi (" + failed.get() + " resim alınamadı)";
            l.finished(msg);
        }

        @SuppressWarnings("deprecation")
        private void processImage(String imgUrl) throws Exception {
            byte[] data = PageImages.download(imgUrl, url);
            if (!alive()) throw new InterruptedException();
            BitmapFactory.Options bo = new BitmapFactory.Options();
            bo.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bo);
            int w = bo.outWidth, h = bo.outHeight;
            if (w < 200 || h < 200) return; // küçük süs resmi
            float scale = screenW / (float) w; // ekranda göründüğü boyuta getir
            int sliceH = Math.round(w * 2.0f);     // ekran oranına yakın parçalar
            int stepH = Math.round(sliceH * 0.8f); // %20 bindirme: baloncuk ikiye bölünmesin
            BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(data, 0, data.length, false);
            if (dec == null) throw new Exception("resim çözülemedi");
            try {
                for (int y = 0; y < h; y += stepH) {
                    if (!alive()) throw new InterruptedException();
                    int bottom = Math.min(h, y + sliceH);
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    o.inSampleSize = scale < 0.5f ? 2 : 1;
                    Bitmap part = dec.decodeRegion(new Rect(0, y, w, bottom), o);
                    if (part == null) continue;
                    int tw = screenW, th = Math.max(1, Math.round((bottom - y) * scale));
                    Bitmap slice = part.getWidth() == tw ? part : Bitmap.createScaledBitmap(part, tw, th, true);
                    if (slice != part) part.recycle();
                    try {
                        Ceviri.prefetchSlice(c, slice);
                    } finally {
                        slice.recycle();
                    }
                    if (bottom >= h) break;
                }
            } finally {
                dec.recycle();
            }
        }
    }
}
