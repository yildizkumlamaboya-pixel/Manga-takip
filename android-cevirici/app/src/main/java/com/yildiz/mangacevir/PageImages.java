package com.yildiz.mangacevir;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Bölüm sayfasındaki manga resimlerinin adreslerini bulur.
 * Görünmez bir tarayıcıda (WebView) sayfayı açar: bot korumalı ve resimleri sonradan yükleyen
 * sitelerde de çalışır. Resimler tarayıcıda indirilmez, sadece adresleri toplanır.
 */
final class PageImages {
    private PageImages() { }

    static final String UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";

    /** Sayfayı aşağı kaydırıp tembel yüklenen resimleri tetikler, sonra adresleri toplar. */
    private static final String JS =
        "(function(){if(window.__mcRun)return;window.__mcRun=1;"
      + "function abs(u){try{return new URL(u,location.href).href}catch(e){return null}}"
      + "function collect(){var out=[],seen={};document.querySelectorAll('img').forEach(function(im){"
      + "var c=[im.getAttribute('data-src'),im.getAttribute('data-lazy-src'),im.getAttribute('data-original'),"
      + "im.getAttribute('data-url'),im.getAttribute('data-cfsrc'),im.getAttribute('src')];"
      + "var ss=im.getAttribute('data-srcset')||im.getAttribute('srcset');"
      + "if(ss){var p=ss.split(',');c.unshift(p[p.length-1].trim().split(' ')[0]);}"
      + "for(var i=0;i<c.length;i++){var u=c[i];if(!u)continue;u=u.trim();if(!u||u.indexOf('data:')==0)continue;"
      + "var a=abs(u);if(a&&!seen[a]){seen[a]=1;out.push(a);}break;}});return out;}"
      + "var y=0,n=0;function step(){var h=Math.max(document.body?document.body.scrollHeight:0,2000);"
      + "y+=1500;window.scrollTo(0,y);n++;if(y<h&&n<400){setTimeout(step,40);}else{setTimeout(function(){"
      + "window.__mcResult=JSON.stringify(collect());},600);}}step();})();";

    @SuppressLint("SetJavaScriptEnabled")
    static List<String> find(Context ctx, String pageUrl, long timeoutMs) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("ana iş parçacığında çalıştırılamaz");
        Handler main = new Handler(Looper.getMainLooper());
        CountDownLatch done = new CountDownLatch(1);
        String[] result = {null};
        WebView[] holder = new WebView[1];
        long deadline = SystemClock.uptimeMillis() + timeoutMs;

        main.post(() -> {
            try {
                WebView w = new WebView(ctx.getApplicationContext());
                holder[0] = w;
                WebSettings s = w.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                s.setUserAgentString(UA);
                s.setLoadsImagesAutomatically(false);
                s.setBlockNetworkImage(true);
                s.setMediaPlaybackRequiresUserGesture(true);
                CookieManager.getInstance().setAcceptCookie(true);
                CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
                // görünmez ama boyutlu olsun ki sayfa düzgün yerleşsin
                w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY));
                w.layout(0, 0, 1080, 2400);
                w.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView v, String url) {
                        v.evaluateJavascript(JS, null);
                    }
                });
                w.loadUrl(pageUrl);
                // sonucu bekle (bot doğrulaması sayfayı yeniden yükleyebilir: JS her yüklemede tekrar çalışır)
                Runnable poll = new Runnable() {
                    @Override public void run() {
                        if (holder[0] == null) return;
                        if (SystemClock.uptimeMillis() > deadline) { done.countDown(); return; }
                        holder[0].evaluateJavascript("window.__mcResult||''", v -> {
                            if (v != null && v.length() > 4) {
                                result[0] = v;
                                done.countDown();
                            } else {
                                main.postDelayed(this, 700);
                            }
                        });
                    }
                };
                main.postDelayed(poll, 1500);
            } catch (Throwable t) {
                done.countDown();
            }
        });

        try {
            done.await(timeoutMs + 3000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            main.post(() -> {
                WebView w = holder[0];
                holder[0] = null;
                if (w != null) {
                    try { w.stopLoading(); w.destroy(); } catch (Exception ignored) { }
                }
            });
        }
        if (Thread.currentThread().isInterrupted()) throw new IOException("iptal");
        if (result[0] == null) throw new IOException("sayfa açılamadı");

        List<String> all = new ArrayList<>();
        try {
            // evaluateJavascript sonucu JSON dizesi olarak gelir: önce dizeyi, sonra diziyi çöz
            String inner = new JSONArray("[" + result[0] + "]").getString(0);
            JSONArray a = new JSONArray(inner);
            for (int i = 0; i < a.length(); i++) all.add(a.getString(i));
        } catch (Exception e) {
            throw new IOException("resim listesi okunamadı");
        }
        return pickChapter(all);
    }

    /** Logolar, reklamlar, kapaklar arasından bölüm resimlerini seçer: aynı klasördeki en kalabalık grup. */
    static List<String> pickChapter(List<String> urls) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String u : urls) {
            String l = u.toLowerCase(Locale.ROOT);
            if (l.contains("logo") || l.contains("icon") || l.contains("avatar") || l.contains("banner")
                || l.contains("/ads") || l.contains("gravatar") || l.endsWith(".svg") || l.endsWith(".gif")) continue;
            String path = u.split("[?#]")[0];
            int slash = path.lastIndexOf('/');
            if (slash < 8) continue;
            String dir = path.substring(0, slash);
            List<String> g = groups.get(dir);
            if (g == null) { g = new ArrayList<>(); groups.put(dir, g); }
            g.add(u);
        }
        List<String> best = new ArrayList<>();
        for (List<String> g : groups.values()) if (g.size() > best.size()) best = g;
        return best.size() >= 3 ? best : new ArrayList<>();
    }

    /** Resmi siteye uygun başlıklarla indirir (bazı siteler başka yerden istenen resmi vermez). */
    static byte[] download(String url, String referer) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", referer);
            c.setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8");
            String ck = null;
            try { ck = CookieManager.getInstance().getCookie(url); } catch (Exception ignored) { }
            if (ck != null) c.setRequestProperty("Cookie", ck);
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int r;
                long total = 0;
                while ((r = in.read(buf)) > 0) {
                    bo.write(buf, 0, r);
                    total += r;
                    if (total > 40L * 1024 * 1024) throw new IOException("resim çok büyük");
                    if (Thread.currentThread().isInterrupted()) throw new IOException("iptal");
                }
                return bo.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }
}
