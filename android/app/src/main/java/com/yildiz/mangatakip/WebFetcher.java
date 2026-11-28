package com.yildiz.mangatakip;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Görünmez tarayıcı (WebView). Okuyucuyla aynı çerezleri kullanır, resimleri indirmez.
 *  - Bot korumalı sitelerde doğrulama kendiliğinden geçince sayfayı alır.
 *  - Bölümleri sonradan (JavaScript ile) yükleyen sitelerde bölümler gelene kadar bekler,
 *    "daha fazla göster" düğmelerine basar ve sitenin veri isteklerini yakalar (SiteData).
 */
final class WebFetcher {
    private WebFetcher() { }

    static final String UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36";

    /** Açılan sayfanın HTML'i, yakalanan veriler ve bağlantılar. */
    static final class Rendered {
        String html = "";
        SiteData.Collected collected = new SiteData.Collected();
    }

    /** Sayfanın HTML'i (eski kullanım). */
    static String fetch(Context ctx, String url, long timeoutMs) throws IOException {
        return render(ctx, url, timeoutMs).html;
    }

    /** Sayfanın düz metni (veri adresleri için: tarayıcı JSON'u metin olarak gösterir). */
    static String fetchText(Context ctx, String url, long timeoutMs) throws IOException {
        return run(ctx, url, timeoutMs, true).html;
    }

    static Rendered render(Context ctx, String url, long timeoutMs) throws IOException {
        return run(ctx, url, timeoutMs, false);
    }

    private static Rendered run(Context ctx, String url, long timeoutMs, boolean textOnly) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("ana iş parçacığında çalıştırılamaz");
        // Aynı anda tek görünmez tarayıcı (çevrimdışı indirmeyle ortak kilit)
        try {
            if (!Offline.HIDDEN_WEB.tryAcquire(2, TimeUnit.MINUTES)) throw new IOException("meşgul");
        } catch (InterruptedException e) {
            throw new IOException("kesildi");
        }
        try {
            return runLocked(ctx, url, timeoutMs, textOnly);
        } finally {
            Offline.HIDDEN_WEB.release();
        }
    }

    private static Rendered runLocked(Context ctx, String url, long timeoutMs, boolean textOnly) throws IOException {
        Handler main = new Handler(Looper.getMainLooper());
        CountDownLatch done = new CountDownLatch(1);
        Rendered out = new Rendered();
        boolean[] finished = {false};
        WebView[] holder = new WebView[1];
        main.post(() -> {
            try {
                WebView w = new WebView(ctx.getApplicationContext());
                holder[0] = w;
                WebSettings s = w.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                s.setLoadsImagesAutomatically(false);
                s.setBlockNetworkImage(true);
                w.setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true);
                }
                boolean early = !textOnly && SiteData.installCapture(w);
                w.setWebViewClient(new WebViewClient() {
                    @Override public void onPageStarted(WebView view, String u, Bitmap fav) {
                        if (!textOnly && !early) view.evaluateJavascript(SiteData.CAPTURE_JS, null);
                    }
                    @Override public void onPageFinished(WebView view, String u) {
                        if (!textOnly && !early) view.evaluateJavascript(SiteData.CAPTURE_JS, null);
                    }
                    @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail d) {
                        finished[0] = true;
                        done.countDown();
                        return true;
                    }
                });
                w.loadUrl(url);
                long start = SystemClock.uptimeMillis();
                int[] lastChapters = {-1};
                int[] lastCaps = {-1};
                int[] calm = {0};
                Runnable[] poll = new Runnable[1];
                Runnable finish = () -> {
                    if (finished[0]) return;
                    String js = textOnly
                        ? "document.body?(document.body.innerText||''):''"
                        : "JSON.stringify({h:document.documentElement?document.documentElement.outerHTML:'',c:" + SiteData.COLLECT_JS + "})";
                    w.evaluateJavascript(js, v -> {
                        if (finished[0]) return;
                        String txt = unquote(v);
                        if (textOnly) {
                            out.html = txt;
                        } else {
                            try {
                                org.json.JSONObject o = new org.json.JSONObject(txt);
                                out.html = o.optString("h", "");
                                out.collected = SiteData.parseCollected(o.optString("c", ""));
                            } catch (Exception e) { out.html = ""; }
                        }
                        finished[0] = true;
                        done.countDown();
                    });
                };
                poll[0] = () -> {
                    if (finished[0]) return;
                    long elapsed = SystemClock.uptimeMillis() - start;
                    if (textOnly) {
                        if (w.getProgress() == 100 || elapsed > timeoutMs) finish.run();
                        else main.postDelayed(poll[0], 500);
                        return;
                    }
                    String status = "(function(){var h=document.documentElement?document.documentElement.outerHTML:'';"
                        + "return JSON.stringify({h:h,c:(window.__mtCap||[]).length,m:" + SiteData.MORE_JS + "});})()";
                    w.evaluateJavascript(status, v -> {
                        if (finished[0]) return;
                        int n = 0, caps = 0;
                        boolean clicked = false;
                        try {
                            org.json.JSONObject o = new org.json.JSONObject(unquote(v));
                            String html = o.optString("h", "");
                            n = html.isEmpty() ? 0 : Parser.parseSeriesPage(html, url).chapters.size();
                            caps = o.optInt("c");
                            clicked = o.optBoolean("m");
                        } catch (Exception ignored) { }
                        boolean loaded = w.getProgress() == 100;
                        // Bölüm sayısı ve yakalanan veri sayısı değişmiyorsa ve düğmeye basılmadıysa sayfa durulmuştur
                        if (loaded && !clicked && n == lastChapters[0] && caps == lastCaps[0]) calm[0]++;
                        else calm[0] = 0;
                        lastChapters[0] = n;
                        lastCaps[0] = caps;
                        boolean ready = (n > 0 && calm[0] >= 1) || (elapsed > 7000 && calm[0] >= 3);
                        if (ready || elapsed > timeoutMs) finish.run();
                        else main.postDelayed(poll[0], 1000);
                    });
                };
                main.postDelayed(poll[0], 2000);
            } catch (Throwable t) {
                finished[0] = true;
                done.countDown();
            }
        });
        try {
            done.await(timeoutMs + 10000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        main.post(() -> {
            finished[0] = true;
            if (holder[0] != null) {
                holder[0].stopLoading();
                holder[0].destroy();
            }
        });
        if (out.html == null || out.html.isEmpty()) throw new IOException("tarayıcıyla da açılamadı");
        if (!textOnly && Parser.parseSeriesPage(out.html, url).chapters.isEmpty() && out.collected.caps.isEmpty()
            && Parser.isChallenge(out.html)) throw new IOException("tarayıcı doğrulaması geçilemedi");
        return out;
    }

    private static String unquote(String v) {
        if (v == null || v.equals("null")) return "";
        try { return new JSONArray("[" + v + "]").getString(0); } catch (Exception e) { return ""; }
    }
}
