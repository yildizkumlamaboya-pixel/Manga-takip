package com.yildiz.mangatakip;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Çevrimdışı okuma: her manga için seçilen sayıda sıradaki bölüm uygulamanın kendi
 * klasörüne (başka uygulamaların göremediği yere) kaydedilir. Okunmamış bölümler okunana kadar kalır,
 * okunan bölüm okunduktan 7 gün sonra kendiliğinden silinir.
 * İnternet yokken okuyucu bölümü bu kopyadan gösterir.
 */
final class Offline {
    private Offline() { }

    static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000; // okunduktan sonra saklama süresi
    static final int ALL = 9999;                          // "okumadığım tüm bölümler"
    static final String HOST = "offline.local";
    private static final String PREFS = "offline";

    /** Bölümler tek tek, sırayla, düşük öncelikli bir iş parçacığında iner (ekran takılmasın). */
    private static final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "cevrimdisi");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static final Set<String> busy = Collections.synchronizedSet(new HashSet<>());
    private static final Set<String> queued = Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * Uygulamada aynı anda en fazla bir görünmez tarayıcı (WebView) açık olsun.
     * Birden fazlası telefonun tarayıcı bileşenini zorlayıp ekranın beyazlamasına yol açıyordu.
     */
    static final java.util.concurrent.Semaphore HIDDEN_WEB = new java.util.concurrent.Semaphore(1, true);

    // İndirme durumu (arayüzde ilerleme göstermek için)
    private static volatile String curSeries = null;
    private static volatile double curNum = -1;
    private static volatile int imgDone = 0, imgTotal = 0;

    static boolean paused(Context ctx) { return prefs(ctx).getBoolean("paused", false); }

    /** Duraklat: süren bölüm yarıda bırakılır (sonra baştan iner), yenileri başlamaz. */
    static void setPaused(Context ctx, boolean p) { prefs(ctx).edit().putBoolean("paused", p).apply(); }

    /** {"paused":..,"series":..,"num":..,"done":..,"total":..,"queue":..} */
    static String status(Context ctx) {
        try {
            JSONObject o = new JSONObject();
            o.put("paused", paused(ctx));
            o.put("series", curSeries == null ? JSONObject.NULL : curSeries);
            o.put("num", curNum);
            o.put("done", imgDone);
            o.put("total", imgTotal);
            o.put("queue", queued.size());
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /* ---------------- Ayarlar ---------------- */

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static int wanted(Context ctx, String series) { return prefs(ctx).getInt("n:" + series, 0); }

    static void setWanted(Context ctx, String series, int n) {
        prefs(ctx).edit().putInt("n:" + series, Math.max(0, Math.min(ALL, n))).apply();
        if (n <= 0) delete(seriesDir(ctx, series)); // kapatınca bu mangadaki kopyalar silinir
    }

    static boolean wifiOnly(Context ctx) { return prefs(ctx).getBoolean("wifi", true); }

    static void setWifiOnly(Context ctx, boolean on) { prefs(ctx).edit().putBoolean("wifi", on).apply(); }

    static boolean isBusy(String series) { return busy.contains(series); }

    /* ---------------- Dosyalar ---------------- */

    static String key(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(Locale.ROOT, "%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    static File root(Context ctx) { return new File(ctx.getFilesDir(), "offline"); }

    static File seriesDir(Context ctx, String series) { return new File(root(ctx), key(series)); }

    static File chapterDir(Context ctx, String series, double num) {
        return new File(seriesDir(ctx, series), Parser.fmt(num));
    }

    static JSONObject index(Context ctx, String series, double num) {
        File f = new File(chapterDir(ctx, series, num), "index.json");
        if (!f.exists()) return null;
        try {
            JSONObject o = new JSONObject(readFile(f));
            if (expired(o)) return null;
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean has(Context ctx, String series, double num) { return index(ctx, series, num) != null; }

    /** Eski sürümde sayfa olarak kaydedilmiş bölüm: yeni yöntemle bir kez daha resim resim denensin. */
    static boolean staleArchive(Context ctx, String series, double num) {
        JSONObject idx = index(ctx, series, num);
        return idx != null && idx.has("archive") && idx.optInt("v", 1) < 2;
    }

    /** Okunduysa ve üstünden 7 gün geçtiyse süresi dolmuştur; okunmamış bölüm beklemede kalır. */
    static boolean expired(JSONObject idx) {
        long readAt = idx.optLong("readAt", 0);
        return readAt > 0 && System.currentTimeMillis() - readAt > KEEP_MS;
    }

    /** Okuduğun bölüm ve ondan önceki 2 bölüm hiç silinmez (geri dönüp bakabilmen için). */
    static final int KEEP_LAST = 3;

    /**
     * Kaldığın yere kadar olan kayıtlı bölümleri "okundu" işaretler (7 günlük süre o an başlar).
     * Kaldığın bölüm ve önceki 2 bölüm işaretlenmez, telefonda kalır.
     */
    static void markReadUpTo(Context ctx, String series, double base) {
        File[] ds = seriesDir(ctx, series).listFiles();
        if (ds == null) return;
        List<double[]> read = new ArrayList<>();
        for (File d : ds) {
            try {
                double n = Double.parseDouble(d.getName());
                if (n <= base && new File(d, "index.json").exists()) read.add(new double[]{n});
            } catch (NumberFormatException ignored) { }
        }
        read.sort((x, y) -> Double.compare(y[0], x[0])); // en yeni başta
        long now = System.currentTimeMillis();
        for (int i = 0; i < read.size(); i++) {
            File f = new File(chapterDir(ctx, series, read.get(i)[0]), "index.json");
            try {
                JSONObject o = new JSONObject(readFile(f));
                boolean keep = i < KEEP_LAST;
                long readAt = o.optLong("readAt", 0);
                if (keep && readAt > 0) { o.remove("readAt"); writeFile(f, o.toString()); }
                else if (!keep && readAt == 0) { o.put("readAt", now); writeFile(f, o.toString()); }
            } catch (Exception ignored) { }
        }
    }

    static List<Double> nums(Context ctx, String series) {
        List<Double> out = new ArrayList<>();
        File[] ds = seriesDir(ctx, series).listFiles();
        if (ds != null) for (File d : ds) {
            try {
                double n = Double.parseDouble(d.getName());
                if (has(ctx, series, n)) out.add(n);
            } catch (NumberFormatException ignored) { }
        }
        Collections.sort(out);
        return out;
    }

    static long size(File f) {
        if (f.isFile()) return f.length();
        long t = 0;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) t += size(c);
        return t;
    }

    static void delete(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) delete(c);
        f.delete();
    }

    /** 7 günü dolan ve yarım kalmış bölümleri siler. */
    static void cleanup(Context ctx) {
        File[] series = root(ctx).listFiles();
        if (series == null) return;
        long now = System.currentTimeMillis();
        for (File s : series) {
            File[] chs = s.listFiles();
            if (chs != null) for (File c : chs) {
                File idx = new File(c, "index.json");
                boolean old;
                try {
                    old = !idx.exists() ? now - c.lastModified() > 24 * 3600_000L
                        : expired(new JSONObject(readFile(idx)));
                } catch (Exception e) {
                    old = true;
                }
                if (old) delete(c);
            }
            String[] left = s.list();
            if (left == null || left.length == 0) s.delete();
        }
    }

    static void clearAll(Context ctx) { delete(root(ctx)); }

    /** Listede olmayan (takipten çıkarılmış) serilerin kopyalarını siler. */
    static void clearOthers(Context ctx, JSONArray urls) {
        Set<String> keep = new HashSet<>();
        try { for (int i = 0; i < urls.length(); i++) keep.add(key(urls.getString(i))); } catch (Exception ignored) { }
        File[] all = root(ctx).listFiles();
        if (all != null) for (File d : all) if (!keep.contains(d.getName())) delete(d);
    }

    /* ---------------- Okuyucuda gösterme ---------------- */

    static String baseUrl(String series, double num) {
        return "https://" + HOST + "/" + key(series) + "/" + Parser.fmt(num) + "/";
    }

    /** Kaydedilmiş bölümü gösteren sade sayfa. */
    static String pageHtml(Context ctx, String series, double num) {
        JSONObject idx = index(ctx, series, num);
        // Türkçeye çevrilmiş resimler (varsa): her resim bir ya da birkaç parça olarak kaydedilir
        JSONObject tr = Tercume.pages(chapterDir(ctx, series, num));
        String base = baseUrl(series, num);
        boolean any = false;
        StringBuilder body = new StringBuilder();
        if (idx != null) {
            JSONArray imgs = idx.optJSONArray("images");
            if (imgs != null) for (int i = 0; i < imgs.length(); i++) {
                String u = imgs.optString(i);
                String name = u.substring(u.lastIndexOf('/') + 1);
                int n = tr == null ? 0 : tr.optInt(name, 0);
                if (n > 0) {
                    any = true;
                    String stem = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
                    body.append("<span class=t>");
                    for (int j = 0; j < n; j++) body.append("<img loading=lazy src='").append(base).append("t_").append(stem).append('_').append(j).append(".jpg'>");
                    body.append("</span><img class=o loading=lazy src='").append(u).append("'>");
                } else {
                    body.append("<img loading=lazy src='").append(u).append("'>");
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><html><head><meta charset=utf-8>")
          .append("<meta name=viewport content='width=device-width,initial-scale=1'>")
          .append("<style>html,body{margin:0;background:#14121a}img{display:block;width:100%;height:auto;min-height:200px}")
          .append(".t{display:block}.o{display:none}body.en .t{display:none}body.en .o{display:block}")
          .append("#lang{position:fixed;right:12px;bottom:90px;z-index:99;background:rgba(20,18,26,.82);color:#fff;border:1.5px solid #7c4dff;")
          .append("border-radius:18px;padding:7px 14px;font:bold 13px sans-serif}")
          .append(".end{color:#a9a3b8;text-align:center;padding:48px 16px 96px;font:15px sans-serif}</style></head><body>");
        sb.append(body);
        sb.append("<div class=end>Bölüm sonu · çevrimdışı kopya").append(any ? " · Türkçe" : "").append("</div>");
        if (any) {
            // TR/EN düğmesi: çeviri ile aslı arasında geçiş (seçim hatırlanır)
            sb.append("<button id=lang>EN</button><script>(function(){var b=document.getElementById('lang');")
              .append("function s(e){document.body.classList.toggle('en',e);b.textContent=e?'TR':'EN';try{localStorage.setItem('mt_en',e?'1':'')}catch(x){}}")
              .append("try{s(!!localStorage.getItem('mt_en'))}catch(x){}b.onclick=function(){s(!document.body.classList.contains('en'))};})();</script>");
        }
        sb.append("</body></html>");
        return sb.toString();
    }

    /** offline.local adreslerindeki resimleri dosyadan verir. */
    static WebResourceResponse serve(Context ctx, Uri u) {
        try {
            List<String> seg = u.getPathSegments();
            if (seg.size() != 3 || seg.get(2).contains("..")) return null;
            File f = new File(new File(new File(root(ctx), seg.get(0)), seg.get(1)), seg.get(2));
            if (!f.isFile()) return null;
            String name = f.getName().toLowerCase(Locale.ROOT);
            String mime = name.endsWith(".png") ? "image/png" : name.endsWith(".webp") ? "image/webp"
                : name.endsWith(".gif") ? "image/gif" : name.endsWith(".avif") ? "image/avif" : "image/jpeg";
            return new WebResourceResponse(mime, null, new FileInputStream(f));
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------------- İndirme ---------------- */

    private static boolean networkAllowed(Context ctx) {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null || cm.getActiveNetwork() == null) return false;
        return !wifiOnly(ctx) || !cm.isActiveNetworkMetered();
    }

    /**
     * Seçilen sayıda sıradaki bölümü (kaldığın yerden sonrası) indirir.
     * chapters: [[num,url],...] herhangi bir sırada. Arka planda çalışır.
     */
    static Future<?> ensure(Context ctx, String series, JSONArray chapters, double base) {
        Context app = ctx.getApplicationContext();
        markReadUpTo(app, series, base);
        int n = wanted(app, series);
        if (n <= 0 || busy.contains(series) || queued.contains(series) || paused(app)) return null;
        List<double[]> nums = new ArrayList<>();
        Map<Double, String> urls = new HashMap<>();
        try {
            for (int i = 0; i < chapters.length(); i++) {
                JSONArray c = chapters.getJSONArray(i);
                double num = c.getDouble(0);
                if (num > base && !urls.containsKey(num)) { nums.add(new double[]{num}); urls.put(num, c.getString(1)); }
            }
        } catch (Exception e) {
            return null;
        }
        nums.sort((a, b) -> Double.compare(a[0], b[0]));
        List<Double> targets = new ArrayList<>();
        for (double[] x : nums) {
            if (targets.size() >= n) break;
            targets.add(x[0]);
        }
        boolean missing = false;
        for (double t : targets) if (!has(app, series, t) || staleArchive(app, series, t)) missing = true;
        if (!missing) return null;
        queued.add(series);
        return pool.submit(() -> {
            queued.remove(series);
            busy.add(series);
            curSeries = series;
            try {
                for (double t : targets) {
                    if (paused(app) || wanted(app, series) <= 0 || !networkAllowed(app)) break;
                    if (has(app, series, t) && !staleArchive(app, series, t)) continue;
                    curNum = t;
                    imgDone = 0;
                    imgTotal = 0;
                    try {
                        saveChapter(app, series, t, urls.get(t));
                        Tercume.enqueue(app, chapterDir(app, series, t), false); // Türkçeye çevir
                    } catch (Exception ignored) { }
                }
            } finally {
                busy.remove(series);
                curSeries = null;
                curNum = -1;
                imgDone = imgTotal = 0;
            }
        });
    }

    /** Listede çevrimdışı açık olan tüm seriler için (arka plan kontrolünden sonra). Bitmesini bekler. */
    static void ensureAll(Context ctx, JSONArray list, JSONObject state, long maxWaitMs) {
        cleanup(ctx);
        List<Future<?>> jobs = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            try {
                JSONObject it = list.getJSONObject(i);
                String url = it.getString("url");
                JSONObject st = state.optJSONObject(url);
                if (st == null) continue;
                double base = !it.isNull("lastRead") && it.has("lastRead") ? it.getDouble("lastRead")
                    : st.has("first") && !st.isNull("first") ? st.getDouble("first") : -1;
                markReadUpTo(ctx, url, base);
                if (wanted(ctx, url) <= 0) continue;
                Future<?> f = ensure(ctx, url, st.optJSONArray("chapters") == null ? new JSONArray() : st.getJSONArray("chapters"), base);
                if (f != null) jobs.add(f);
            } catch (Exception ignored) { }
        }
        long until = System.currentTimeMillis() + maxWaitMs;
        for (Future<?> f : jobs) {
            try { f.get(Math.max(1, until - System.currentTimeMillis()), TimeUnit.MILLISECONDS); } catch (Exception ignored) { }
        }
        Tercume.enqueueMissing(ctx); // çevrilmemiş bölümler
    }

    /** Okuyucudaki "Çevir" düğmesi için: bu bölümü hemen telefona indir. */
    static void saveNow(Context ctx, String series, double num, String url) throws Exception {
        if (has(ctx, series, num) && archiveFile(ctx, series, num) == null) return; // sayfa kaydıysa resim resim tekrar dene
        saveChapter(ctx.getApplicationContext(), series, num, url);
    }

    /** İndirilen bölümün resim ilerlemesi: [inen, toplam] */
    static int[] progress() { return new int[]{imgDone, imgTotal}; }

    private static void saveChapter(Context ctx, String series, double num, String url) throws Exception {
        File dir = chapterDir(ctx, series, num);
        File tmp = new File(dir.getPath() + ".tmp");
        delete(tmp);
        tmp.mkdirs();
        JSONObject idx = new JSONObject();
        idx.put("num", num);
        idx.put("url", url);

        boolean viaImages = false;
        try {
            viaImages = saveImages(ctx, series, num, url, tmp, idx);
        } catch (IOException e) {
            if ("duraklatıldı".equals(e.getMessage())) { delete(tmp); throw e; }
        }
        if (!viaImages) {
            // Resimler bulunamadı ya da düzgün inmedi: bölümü sayfa olarak kaydet
            if (paused(ctx)) { delete(tmp); throw new IOException("duraklatıldı"); }
            // Kilitli bölüm (giriş gerekiyor): boş sayfa kaydetme; kullanıcı giriş yapınca tekrar denenir
            if (lockedPage(ctx, url)) {
                delete(tmp);
                Kayit.add("Bölüm " + num + " kilitli: siteye okuyucunun içinden giriş yapılmalı");
                throw new IOException("giriş gerekli");
            }
            for (File f : tmp.listFiles() == null ? new File[0] : tmp.listFiles()) delete(f);
            imgDone = 0;
            imgTotal = 0;
            File page = new File(tmp, "sayfa.mht");
            if (!saveArchive(ctx, url, page, 60000)) { delete(tmp); throw new IOException("bölüm kaydedilemedi"); }
            idx.put("archive", page.getName());
            idx.put("images", new JSONArray());
        }
        idx.put("at", System.currentTimeMillis());
        idx.put("v", 2);
        writeFile(new File(tmp, "index.json"), idx.toString());
        delete(dir);
        if (!tmp.renameTo(dir)) throw new IOException("kaydedilemedi");
    }

    /**
     * Resim resim indirir ve kontrol eder. Bozuk resim tekrar indirilir; küçük (ikon/reklam) resimler atılır.
     * Sonuç şüpheliyse (çok az resim, çok hata) false döner, sayfa olarak kaydedilir.
     */
    private static boolean saveImages(Context ctx, String series, double num, String url, File tmp, JSONObject idx) throws Exception {
        // Resim listesini API'sinden veren siteler
        // Site taşındıysa (eski alan adı yenisine yönlendiriyorsa) resimler yeni adresle istenmeli
        String ref = finalUrl(ctx, url);
        List<String> api = SiteApi.pages(ctx, url);
        if (api.size() >= 3 && fetchImages(ctx, series, num, ref, api, tmp, idx)) return true;
        // Önce hafif yol: sayfayı düz indirip resim adreslerini oradan bul
        ImagePick.Result fast = grabFastResult(ctx, url);
        if (fast.urls.size() >= 3 && fetchImages(ctx, series, num, ref, fast.urls, tmp, idx)) return true;
        if (fast.trusted && fast.urls.size() >= 3) return false; // sitenin kendi listesi bile inmediyse sayfa olarak kaydet
        // Düz sayfada bölüm resimleri yoktu (sonradan yükleniyor) ya da çıkanlar ikondu: görünmez tarayıcıyla bak
        for (File old : tmp.listFiles() == null ? new File[0] : tmp.listFiles()) delete(old);
        List<String> imgs = grab(ctx, url, 45000);
        if (imgs.size() < 3 || imgs.equals(fast.urls)) return false;
        return fetchImages(ctx, series, num, ref, imgs, tmp, idx);
    }

    /** Yönlendirmelerden sonraki gerçek bölüm adresi (bulunamazsa kendisi). */
    private static String finalUrl(Context ctx, String url) {
        try {
            HttpURLConnection c = Net.open(ctx, url);
            try {
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(ctx));
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                c.getResponseCode();
                String u = c.getURL().toString();
                return u.startsWith("http") ? u : url;
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            return url;
        }
    }

    /** Dosyanın ilk baytlarına bakıp resim türünü bulur (sunucunun söylediği türe güvenmeden); resim değilse null. */
    static String sniffExt(File f) {
        byte[] h = new byte[16];
        int n;
        try (InputStream in = new java.io.FileInputStream(f)) { n = in.read(h); } catch (IOException e) { return null; }
        if (n < 12) return null;
        if ((h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8) return ".jpg";
        if ((h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return ".png";
        if (h[0] == 'G' && h[1] == 'I' && h[2] == 'F') return ".gif";
        if (h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F' && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') return ".webp";
        if (h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
            String brand = new String(h, 8, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            return brand.startsWith("avi") ? ".avif" : ".heic";
        }
        return null;
    }

    /** Listeyi indirir ve denetler; bölüm olarak güvenilir değilse false. */
    private static boolean fetchImages(Context ctx, String series, double num, String url, List<String> imgs,
                                       File tmp, JSONObject idx) throws Exception {
        imgDone = 0;
        imgTotal = imgs.size();
        String ua = WebSettings.getDefaultUserAgent(ctx);
        // Aynı anda 5 resim iner (sırayla indirmekten kat kat hızlı); sıra korunur
        final int n = imgs.size();
        final String[] nameAt = new String[n];
        final int[][] sizeAt = new int[n][];
        final java.util.concurrent.atomic.AtomicInteger failedA = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger doneA = new java.util.concurrent.atomic.AtomicInteger();
        ExecutorService dl = Executors.newFixedThreadPool(Math.max(1, Math.min(5, n)));
        List<Future<?>> parts = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            final int i = k;
            parts.add(dl.submit(() -> {
                if (paused(ctx)) return;
                try {
                    String name = download(ctx, imgs.get(i), url, ua, tmp, i);
                    int[] wh = imageSize(new File(tmp, name));
                    // Bölüm sayfası olamayacak resimleri (ikon, tepki, reklam) at
                    if (wh != null && ImagePick.tooSmall(wh[0], wh[1])) new File(tmp, name).delete();
                    else { nameAt[i] = name; sizeAt[i] = wh; }
                } catch (IOException e) {
                    failedA.incrementAndGet();
                }
                imgDone = doneA.incrementAndGet();
            }));
        }
        dl.shutdown();
        for (Future<?> f : parts) {
            try { f.get(); } catch (Exception ignored) { }
        }
        if (paused(ctx)) throw new IOException("duraklatıldı");
        int failed = failedA.get();
        List<String> names = new ArrayList<>();
        List<int[]> sizes = new ArrayList<>();
        for (int i = 0; i < n; i++) if (nameAt[i] != null) { names.add(nameAt[i]); sizes.add(sizeAt[i]); }
        // Diğerlerinden çok dar olanlar araya karışmış kapak/ikondur
        List<Integer> bad = ImagePick.outliers(sizes);
        JSONArray keep = new JSONArray();
        for (int i = 0; i < names.size(); i++) {
            if (bad.contains(i)) new File(tmp, names.get(i)).delete();
            else keep.put(baseUrl(series, num) + names.get(i));
        }
        // Resimlerin %15'inden fazlası inmediyse ya da 3'ten az geçerli resim kaldıysa güvenme
        if (keep.length() < 3 || failed > Math.max(1, imgs.size() * 0.15)) return false;
        idx.put("images", keep);
        return true;
    }

    private static String download(Context ctx, String img, String referer, String ua, File dir, int i) throws IOException {
        IOException last = null;
        String origin = referer;
        try { java.net.URL r = new java.net.URL(referer); origin = r.getProtocol() + "://" + r.getHost() + "/"; } catch (Exception ignored) { }
        String imgOrigin = null;
        try { java.net.URL r = new java.net.URL(img); imgOrigin = r.getProtocol() + "://" + r.getHost() + "/"; } catch (Exception ignored) { }
        // Reddedilirse sırayla: bölüm adresi, sitenin ana adresi, resmin kendi sitesi, referanssız
        String[] refs = {referer, origin, imgOrigin, null};
        int refIdx = 0;
        for (int attempt = 0; attempt < 5; attempt++) {
            String useRef = refs[Math.min(refIdx, refs.length - 1)];
            HttpURLConnection c = Net.open(ctx, img);
            try {
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", ua);
                if (useRef != null) c.setRequestProperty("Referer", useRef);
                c.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
                String cookie = CookieManager.getInstance().getCookie(img);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                int code = c.getResponseCode();
                if (code == 401 || code == 403 || code == 404) { refIdx++; throw new IOException("resim " + code); }
                if (code != 200) throw new IOException("resim " + code);
                File f = new File(dir, String.format(Locale.ROOT, "%03d.part", i));
                long expected = c.getContentLengthLong();
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                    byte[] buf = new byte[32768];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                }
                // Yarım inen ya da bozuk dosyayı tekrar indir
                if (expected > 0 && f.length() < expected) { f.delete(); throw new IOException("yarım indi"); }
                // Tür sunucunun etiketinden değil, dosyanın içinden (bazı siteler resmi "text/html" diye gönderir)
                String ext = sniffExt(f);
                if (ext == null) { f.delete(); refIdx++; throw new IOException("resim değil"); }
                String name = String.format(Locale.ROOT, "%03d%s", i, ext);
                File named = new File(dir, name);
                named.delete();
                if (!f.renameTo(named)) { f.delete(); throw new IOException("kaydedilemedi"); }
                int[] wh = imageSize(named);
                if (wh == null && !ext.equals(".avif") && !ext.equals(".heic")) { named.delete(); throw new IOException("bozuk resim"); }
                return name;
            } catch (IOException e) {
                last = e;
                SystemClock.sleep(refIdx > 0 ? 200 : 600);
            } finally {
                c.disconnect();
            }
        }
        throw last;
    }

    /** Resmin boyutunu çözmeden okur; resim değilse ya da bozuksa null. */
    static int[] imageSize(File f) {
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
        return o.outWidth > 0 && o.outHeight > 0 ? new int[]{o.outWidth, o.outHeight} : null;
    }

    /* ---------------- Sayfa olarak kaydetme (resimler düzgün inmezse) ---------------- */

    /** Bölüm sayfa olarak kaydedildiyse dosyası, değilse null. */
    static File archiveFile(Context ctx, String series, double num) {
        JSONObject idx = index(ctx, series, num);
        if (idx == null || !idx.has("archive")) return null;
        File f = new File(chapterDir(ctx, series, num), idx.optString("archive"));
        return f.isFile() ? f : null;
    }

    /** Tembel yüklenen resimleri hemen yükletir; hepsi yüklenince/zaman dolunca 'ok' döner. */
    private static final String EAGER_JS =
        "(function(){if(window.__mtGrab!==2)return '0:1';document.querySelectorAll('img').forEach(function(i){i.loading='eager';"
        + "var d=i.getAttribute('data-src')||i.getAttribute('data-lazy-src')||i.getAttribute('data-original')||i.getAttribute('data-cfsrc')"
        + "||i.getAttribute('data-url')||i.getAttribute('data-ll-src')||i.getAttribute('data-echo')||i.getAttribute('data-wpfc-original-src');"
        + "var ss=i.getAttribute('data-srcset')||i.getAttribute('data-lazy-srcset');if(!d&&ss){var p=ss.split(',');d=p[p.length-1].trim().split(' ')[0];}"
        + "if(d&&(!i.getAttribute('src')||i.getAttribute('src').indexOf('data:')===0||i.src.indexOf('loading')>=0||i.src.indexOf('lazy')>=0||i.src.indexOf('placeholder')>=0))i.src=d;});"
        + "var imgs=[].slice.call(document.images).filter(function(i){return i.src&&i.src.indexOf('data:')!==0;});"
        + "var left=imgs.filter(function(i){return !i.complete;}).length;return imgs.length+':'+left;})()";

    /** Bölüm sayfasını görünmez tarayıcıda açar, resimleri yükletir ve sayfayı tek dosya (MHTML) olarak kaydeder. */
    static boolean saveArchive(Context ctx, String url, File out, long timeoutMs) {
        try {
            if (!HIDDEN_WEB.tryAcquire(3, TimeUnit.MINUTES)) return false;
        } catch (InterruptedException e) {
            return false;
        }
        Handler main = new Handler(Looper.getMainLooper());
        CountDownLatch done = new CountDownLatch(1);
        boolean[] ok = {false};
        WebView[] holder = new WebView[1];
        try {
            main.post(() -> {
                try {
                    WebView w = new WebView(ctx);
                    holder[0] = w;
                    sizeOffscreen(w);
                    WebSettings st = w.getSettings();
                    st.setJavaScriptEnabled(true);
                    st.setDomStorageEnabled(true);
                    w.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                    if (android.os.Build.VERSION.SDK_INT >= 26) w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true);
                    w.setWebViewClient(new WebViewClient() {
                        @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail d) {
                            done.countDown();
                            return true;
                        }
                    });
                    w.loadUrl(url);
                    long start = SystemClock.uptimeMillis();
                    Runnable poll = new Runnable() {
                        @Override public void run() {
                            if (done.getCount() == 0) return;
                            boolean late = SystemClock.uptimeMillis() - start > timeoutMs;
                            if (w.getProgress() < 100 && !late) { main.postDelayed(this, 1000); return; }
                            w.evaluateJavascript(SCROLL_JS, null); // önce sonuna kadar kaydır: tembel resimler yüklensin
                            w.evaluateJavascript(EAGER_JS, v -> {
                                String r = v == null ? "" : v.replace("\"", "");
                                String[] p = r.split(":");
                                int total = p.length == 2 ? safeInt(p[0]) : 0, left = p.length == 2 ? safeInt(p[1]) : 1;
                                if ((total >= 3 && left == 0) || late) {
                                    if (total < 3) { done.countDown(); return; }
                                    // Resimler yerleşsin diye kısa bekle, sonra kaydet
                                    main.postDelayed(() -> w.saveWebArchive(out.getPath(), false, path -> {
                                        ok[0] = path != null && out.length() > 50_000;
                                        done.countDown();
                                    }), 1500);
                                } else {
                                    main.postDelayed(this, 1500);
                                }
                            });
                        }
                    };
                    main.postDelayed(poll, 2500);
                } catch (Throwable t) {
                    done.countDown();
                }
            });
            try { done.await(timeoutMs + 15000, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        } finally {
            main.post(() -> { if (holder[0] != null) { holder[0].stopLoading(); holder[0].destroy(); } });
            HIDDEN_WEB.release();
        }
        return ok[0];
    }

    /** Ekrana takılmayan tarayıcıya telefon ekranı boyutu ver (yoksa sayfa kaydırılamaz, resimler yüklenmez). */
    private static void sizeOffscreen(WebView w) {
        w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY));
        w.layout(0, 0, 1080, 2340);
    }

    private static int safeInt(String s) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; } }

    /* ---------------- Bölüm sayfasından resim adreslerini bulma ---------------- */

    private static final String SCROLL_JS =
        "(function(){if(window.__mtGrab)return;window.__mtGrab=1;var y=0;var t=setInterval(function(){"
        + "document.querySelectorAll('img[loading=lazy]').forEach(function(i){i.loading='eager';});"
        + "var h=Math.max(innerHeight||0,900)*2;y+=h;scrollTo(0,y);n=(window.__mtN=(window.__mtN||0)+1);"
        + "if(y>document.documentElement.scrollHeight+h||n>400){clearInterval(t);window.__mtGrab=2;}},120);})()";

    private static final String COLLECT_JS =
        "(function(){if(window.__mtGrab!==2)return '';"
        + "var sel='#readerarea img,.reading-content img,img.wp-manga-chapter-img,img.ts-main-image,#chapter-reader img,#chapter_imgs img,"
        + "#chapter-images img,.chapter-images img,.reader-area img,.page-break img,#chapterContent img,.chapter-content img,"
        + ".container-chapter-reader img,#vungdoc img,.vung-doc img,#reader img,.reader-main img,.chapter-container img';"
        + "var list=document.querySelectorAll(sel);var area=list.length>=3;if(!area)list=document.querySelectorAll('img');var out=[];"
        + "[].forEach.call(list,function(i){"
        + "var c=[i.getAttribute('data-src'),i.getAttribute('data-lazy-src'),i.getAttribute('data-original'),i.getAttribute('data-cfsrc'),i.currentSrc,i.getAttribute('src')];"
        + "for(var k=0;k<c.length;k++){var v=c[k];if(v&&v.trim()&&v.indexOf('data:')!==0){try{out.push(new URL(v.trim(),location.href).href);}catch(e){}break;}}});"
        + "return JSON.stringify({area:area,urls:out});})()";

    /** Bölüm sayfasını düz HTTP ile indirip <img> adreslerini çıkarır (tarayıcı açmadan). */
    static List<String> grabFast(Context ctx, String url) { return grabFastResult(ctx, url).urls; }

    static ImagePick.Result grabFastResult(Context ctx, String url) {
        ImagePick.Result out = new ImagePick.Result(new ArrayList<>(), false);
        try {
            HttpURLConnection c = Net.open(ctx, url);
            try {
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(ctx));
                c.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");
                c.setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9");
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                if (c.getResponseCode() != 200) return out;
                String html = Net.readAll(c.getInputStream());
                out = ImagePick.fromHtml(html, url);
            } finally {
                c.disconnect();
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Bölüm sayfasını görünmez tarayıcıda açar, kaydırır ve sayfadaki resim adreslerini döndürür. */
    static List<String> grab(Context ctx, String url, long timeoutMs) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("ana iş parçacığı");
        try {
            if (!HIDDEN_WEB.tryAcquire(3, TimeUnit.MINUTES)) throw new IOException("meşgul");
        } catch (InterruptedException e) {
            throw new IOException("kesildi");
        }
        try {
            return grabLocked(ctx, url, timeoutMs);
        } finally {
            HIDDEN_WEB.release();
        }
    }

    private static List<String> grabLocked(Context ctx, String url, long timeoutMs) {
        Handler main = new Handler(Looper.getMainLooper());
        CountDownLatch done = new CountDownLatch(1);
        List<String> out = new ArrayList<>();
        WebView[] holder = new WebView[1];
        main.post(() -> {
            try {
                WebView w = new WebView(ctx);
                holder[0] = w;
                sizeOffscreen(w);
                WebSettings s = w.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                s.setBlockNetworkImage(true); // resimleri ayrıca indiriyoruz
                s.setUseWideViewPort(true);
                s.setLoadWithOverviewMode(true);
                // Ekrandaki sayfalarla çizim yarışına girmesin: yazılımla çiz, ekrana hiç takma
                w.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true);
                }
                w.setWebViewClient(new WebViewClient() {
                    @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail d) {
                        done.countDown();
                        return true;
                    }
                });
                w.loadUrl(url);
                long start = SystemClock.uptimeMillis();
                Runnable poll = new Runnable() {
                    @Override public void run() {
                        if (done.getCount() == 0) return;
                        if (SystemClock.uptimeMillis() - start > timeoutMs) { done.countDown(); return; }
                        if (w.getProgress() < 100) { main.postDelayed(this, 500); return; }
                        w.evaluateJavascript(SCROLL_JS, null);
                        w.evaluateJavascript(COLLECT_JS, v -> {
                            String json;
                            try { json = new JSONArray("[" + v + "]").getString(0); } catch (Exception e) { json = ""; }
                            if (json.startsWith("{")) {
                                try {
                                    JSONObject r = new JSONObject(json);
                                    JSONArray a = r.getJSONArray("urls");
                                    List<String> raw = new ArrayList<>();
                                    for (int i = 0; i < a.length(); i++) raw.add(a.getString(i));
                                    out.addAll(ImagePick.clean(raw, r.optBoolean("area")));
                                } catch (Exception ignored) { }
                                done.countDown();
                            } else {
                                main.postDelayed(this, 400);
                            }
                        });
                    }
                };
                main.postDelayed(poll, 2500);
            } catch (Throwable t) {
                done.countDown();
            }
        });
        try { done.await(timeoutMs + 8000, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        main.post(() -> { if (holder[0] != null) { holder[0].stopLoading(); holder[0].destroy(); } });
        return out;
    }

    /* ---------------- Yardımcılar ---------------- */

    static String readFile(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) { return Net.readAll(in); }
    }

    static void writeFile(File f, String s) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) { out.write(s.getBytes("UTF-8")); }
    }

    /**
     * Ayarlar ekranı için ayrıntı: verilen serilerden kopyası olanlar
     * [{"url":..,"nums":[..],"size":..,"busy":..}] ve listede olmayan kopyalar {"url":null,"size":..}.
     */
    static String details(Context ctx, JSONArray urls) {
        JSONArray out = new JSONArray();
        Set<String> known = new HashSet<>();
        try {
            for (int i = 0; i < urls.length(); i++) {
                String u = urls.getString(i);
                File d = seriesDir(ctx, u);
                known.add(d.getName());
                List<Double> ns = nums(ctx, u);
                if (ns.isEmpty() && !isBusy(u)) continue;
                JSONObject o = new JSONObject();
                o.put("url", u);
                JSONArray a = new JSONArray();
                for (double n : ns) a.put(n);
                o.put("nums", a);
                o.put("size", size(d));
                o.put("busy", isBusy(u));
                out.put(o);
            }
            long other = 0;
            File[] all = root(ctx).listFiles();
            if (all != null) for (File d : all) if (!known.contains(d.getName())) other += size(d);
            if (other > 0) {
                JSONObject o = new JSONObject();
                o.put("url", JSONObject.NULL);
                o.put("size", other);
                out.put(o);
            }
        } catch (Exception ignored) { }
        return out.toString();
    }

    /** Bir mangadaki tüm kopyaları siler (çevrimdışı ayarı kalır, sonra yeniden iner). */
    static void clearSeries(Context ctx, String series) { delete(seriesDir(ctx, series)); }

    /** Arayüz için özet: {"n":..,"nums":[..],"size":..,"busy":..} */
    static String summary(Context ctx, String series) {
        try {
            JSONObject o = new JSONObject();
            o.put("n", wanted(ctx, series));
            JSONArray a = new JSONArray();
            for (double d : nums(ctx, series)) a.put(d);
            o.put("nums", a);
            o.put("size", size(seriesDir(ctx, series)));
            o.put("busy", isBusy(series));
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /** Bölüm sayfası "kilitli / giriş yapın" mı diyor? (oturum çereziyle bakılır) */
    static boolean lockedPage(Context ctx, String url) {
        try {
            HttpURLConnection c = Net.open(ctx, url);
            try {
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(ctx));
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                if (c.getResponseCode() != 200) return false;
                String t = Net.readAll(c.getInputStream()).toLowerCase(Locale.ROOT);
                return t.matches("(?s).*(kilitli b[öo]l[üu]m|b[öo]l[üu]m[üu] g[öo]r[üu]nt[üu]lemek i[çc]in|login to (read|view|continue)|sign in to (read|view)|log in to (read|view)|this chapter is locked|unlock this chapter).*");
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            return false;
        }
    }

    /* ---------------- Okuyucudan ekran yakalamayla kaydetme ---------------- */

    /** İnternet var mı? (sayfa kaydı yerine sitenin kendisini açmak için) */
    static boolean online(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) { return true; }
    }

    /** Ekrandan kaydedilecek bölüm için boş geçici klasör. */
    static File captureStart(Context ctx, String series, double num) {
        File tmp = new File(chapterDir(ctx, series, num).getPath() + ".cap");
        delete(tmp);
        tmp.mkdirs();
        return tmp;
    }

    /** Ekrandan kaydedilen sayfaları bölüm olarak yerine koyar (sayfa kaydının yerine geçer). */
    static void captureCommit(Context ctx, String series, double num, String url, File tmp, List<String> names) throws Exception {
        JSONObject idx = new JSONObject();
        idx.put("num", num);
        idx.put("url", url);
        JSONArray imgs = new JSONArray();
        for (String n : names) imgs.put(baseUrl(series, num) + n);
        idx.put("images", imgs);
        idx.put("captured", true);
        idx.put("at", System.currentTimeMillis());
        idx.put("v", 2);
        writeFile(new File(tmp, "index.json"), idx.toString());
        File dir = chapterDir(ctx, series, num);
        delete(dir);
        if (!tmp.renameTo(dir)) throw new IOException("kaydedilemedi");
    }
}
