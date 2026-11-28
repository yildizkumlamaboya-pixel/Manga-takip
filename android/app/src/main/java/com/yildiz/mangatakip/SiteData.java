package com.yildiz.mangatakip;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebView;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Siteyi tanımadan bölüm bulma (genel yol):
 *  - Gizli tarayıcıda sayfayı açar, sitenin arka planda çektiği verileri yakalar,
 *    "daha fazla göster" düğmelerine basar, sayfadaki bağlantıları toplar.
 *  - Bağlantılardan bölüm çıkmazsa yakalanan verilerden ChapterMiner ile bulur, kalan sayfaları okur.
 *  - Öğrendiği yolu (tarif) seri başına saklar; sonraki kontroller tarayıcı açmadan veriyi okur.
 */
final class SiteData {
    private SiteData() { }

    /** Sayfanın veri isteklerini (fetch / XHR) yakalar. Sayfa başlarken çalışmalı. */
    static final String CAPTURE_JS =
        "(function(){if(window.__mtCapOn)return;window.__mtCapOn=1;window.__mtCap=window.__mtCap||[];var tot=0;"
        + "function keep(u,t){try{if(!t)return;t=String(t).trim();if(t.length<20||t.length>3e6)return;var c=t.charAt(0);"
        + "if(c!=='{'&&c!=='[')return;if(window.__mtCap.length>=60||tot>8e6)return;tot+=t.length;"
        + "window.__mtCap.push({u:new URL(u,location.href).href,b:t});}catch(e){}}"
        + "var F=window.fetch;if(F){window.fetch=function(i,o){var u=(i&&i.url)||i;return F.apply(this,arguments).then(function(r){"
        + "try{var ct=(r.headers&&r.headers.get('content-type'))||'';if(!/image|video|audio|font|css|html/i.test(ct))"
        + "r.clone().text().then(function(t){keep(u,t);}).catch(function(){});}catch(e){}return r;});};}"
        + "var X=XMLHttpRequest.prototype,O=X.open,S=X.send;X.open=function(m,u){this.__mtU=u;return O.apply(this,arguments);};"
        + "X.send=function(){var x=this;try{x.addEventListener('load',function(){try{if(!x.responseType||x.responseType==='text')keep(x.__mtU,x.responseText);"
        + "else if(x.responseType==='json')keep(x.__mtU,JSON.stringify(x.response));}catch(e){}});}catch(e){}return S.apply(this,arguments);};"
        + "})()";

    /** Yakalanan verileri, gömülü sayfa verisini (Next.js/Nuxt) ve bağlantıları döndürür. */
    static final String COLLECT_JS =
        "(function(){var caps=(window.__mtCap||[]).slice();"
        + "try{var nd=document.getElementById('__NEXT_DATA__');if(nd&&nd.textContent.length<5e6)caps.push({u:location.href,b:nd.textContent});}catch(e){}"
        + "try{if(window.__NUXT__)caps.push({u:location.href,b:JSON.stringify(window.__NUXT__)});}catch(e){}"
        + "var links=[];var as=document.querySelectorAll('a[href]');for(var i=0;i<as.length&&links.length<3000;i++){links.push(as[i].getAttribute('href'));}"
        + "return JSON.stringify({caps:caps,links:links});})()";

    /** "Daha fazla göster / Tüm bölümler" düğmelerine basar (en fazla 15 kez). Basıldıysa true. */
    static final String MORE_JS =
        "(function(){window.__mtMore=window.__mtMore||0;if(window.__mtMore>=15)return false;"
        + "var rx=/^\\s*(daha\\s+fazla(\\s+(göster|yükle|bölüm))?|tümünü\\s+göster|tüm\\s+bölümler(i\\s+göster)?|bölümlerin\\s+tamamı|devamını\\s+(gör|göster)|load\\s+more|show\\s+(more|all)|view\\s+all|see\\s+all|more\\s+chapters|all\\s+chapters)\\s*$/i;"
        + "var els=document.querySelectorAll('button,a,[role=button],div[class*=more],span[class*=more]');"
        + "for(var i=0;i<els.length;i++){var e=els[i];var t=(e.innerText||'').trim();if(!t||t.length>40||!rx.test(t))continue;"
        + "if(e.tagName==='A'){var h=e.getAttribute('href')||'';if(h&&h!=='#'&&h.indexOf('javascript:')!==0)continue;}"
        + "var r=e.getBoundingClientRect();if(r.width<1||r.height<1)continue;"
        + "try{e.scrollIntoView({block:'center'});e.click();window.__mtMore++;return true;}catch(x){}}"
        + "try{window.scrollTo(0,document.body.scrollHeight);}catch(x){}return false;})()";

    /** Bu tarayıcıda sayfa açılırken veri yakalamayı en baştan başlatır (destekleniyorsa). */
    static boolean installCapture(WebView w) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(w, CAPTURE_JS, Collections.singleton("*"));
                return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /* ---------------- Toplanan veri ---------------- */

    static final class Collected {
        List<ChapterMiner.Capture> caps = new ArrayList<>();
        List<String> links = new ArrayList<>();
    }

    /** COLLECT_JS sonucunu (evaluateJavascript'in döndürdüğü tırnaklı metin) çözer. */
    static Collected parseCollected(String evalResult) {
        Collected c = new Collected();
        try {
            String raw = evalResult;
            if (raw != null && raw.startsWith("\"")) raw = new JSONArray("[" + raw + "]").getString(0);
            if (raw == null || raw.isEmpty() || "null".equals(raw)) return c;
            JSONObject o = new JSONObject(raw);
            JSONArray caps = o.optJSONArray("caps");
            if (caps != null) for (int i = 0; i < caps.length(); i++) {
                JSONObject x = caps.optJSONObject(i);
                if (x != null) c.caps.add(new ChapterMiner.Capture(x.optString("u"), x.optString("b")));
            }
            JSONArray links = o.optJSONArray("links");
            if (links != null) for (int i = 0; i < links.length(); i++) c.links.add(links.optString(i));
        } catch (Exception ignored) { }
        return c;
    }

    /* ---------------- Tarifler ---------------- */

    private static SharedPreferences recipes(Context ctx) {
        return ctx.getSharedPreferences("site-recipes", Context.MODE_PRIVATE);
    }

    static ChapterMiner.Recipe recipe(Context ctx, String seriesUrl) {
        try { return ChapterMiner.Recipe.fromJson(new JSONObject(recipes(ctx).getString(seriesUrl, "{}"))); }
        catch (Exception e) { return null; }
    }

    static void saveRecipe(Context ctx, String seriesUrl, ChapterMiner.Recipe r) {
        if (r == null) return;
        recipes(ctx).edit().putString(seriesUrl, r.toJson().toString()).apply();
    }

    static void forgetRecipe(Context ctx, String seriesUrl) {
        recipes(ctx).edit().remove(seriesUrl).apply();
    }

    /* ---------------- Ana yollar ---------------- */

    /**
     * Toplanan verilerden bölümleri çıkarır; eksik sayfaları okur, tarifi kaydeder.
     * dom: sayfadaki bağlantılardan bulunanlar (birleştirilir). Hiçbir şey yoksa boş liste.
     */
    static List<Parser.Chapter> fromCollected(Context ctx, String pageUrl, Collected col, List<Parser.Chapter> dom) {
        ChapterMiner.Found f = ChapterMiner.mine(pageUrl, col.caps, col.links, null);
        if (f.chapters.isEmpty()) return dom;
        List<Parser.Chapter> out = readRest(ctx, pageUrl, f);
        saveRecipe(ctx, pageUrl, f.recipe);
        // Sayfadaki bağlantıların adresleri öncelikli; veride kilitli görünenler çıkarılır
        return ChapterMiner.dropLocked(ChapterMiner.merge(dom, out), f.locked);
    }

    /** Kaydedilmiş tarifle, tarayıcı açmadan bölümleri okur. Tarif yoksa ya da işe yaramazsa null. */
    static List<Parser.Chapter> viaRecipe(Context ctx, String pageUrl) {
        ChapterMiner.Recipe r = recipe(ctx, pageUrl);
        if (r == null) return null;
        try {
            String body = json(ctx, r.api, pageUrl);
            List<ChapterMiner.Capture> caps = new ArrayList<>();
            caps.add(new ChapterMiner.Capture(r.api, body));
            ChapterMiner.Found f = ChapterMiner.mine(pageUrl, caps, null, r);
            if (f.chapters.isEmpty()) return null;
            return readRest(ctx, pageUrl, f);
        } catch (Exception e) {
            return null;
        }
    }

    /** Sayfalı verinin kalan sayfalarını okuyup birleştirir. */
    private static List<Parser.Chapter> readRest(Context ctx, String pageUrl, ChapterMiner.Found f) {
        List<Parser.Chapter> out = f.chapters;
        long until = System.currentTimeMillis() + 90_000;
        for (String more : f.morePages) {
            if (System.currentTimeMillis() > until) break;
            try {
                List<ChapterMiner.Capture> one = new ArrayList<>();
                one.add(new ChapterMiner.Capture(more, json(ctx, more, pageUrl)));
                ChapterMiner.Found g = ChapterMiner.mine(pageUrl, one, null, f.recipe);
                if (g.chapters.isEmpty()) break;
                out = ChapterMiner.merge(out, g.chapters);
            } catch (Exception e) { break; }
        }
        String next = f.next;
        for (int i = 0; next != null && i < 60 && System.currentTimeMillis() < until; i++) {
            try {
                List<ChapterMiner.Capture> one = new ArrayList<>();
                one.add(new ChapterMiner.Capture(next, json(ctx, next, pageUrl)));
                ChapterMiner.Found g = ChapterMiner.mine(pageUrl, one, null, f.recipe);
                if (g.chapters.isEmpty()) break;
                int before = out.size();
                out = ChapterMiner.merge(out, g.chapters);
                if (out.size() == before) break;
                next = g.next;
            } catch (Exception e) { break; }
        }
        return out;
    }

    /**
     * Sayfayı gizli tarayıcıda açıp hem bağlantılardan hem verilerden bölüm bulur.
     * Dönen Series'te başlık/kapak sayfadan, bölümler ikisinin birleşimidir.
     */
    static Parser.Series discover(Context ctx, String pageUrl) throws IOException {
        WebFetcher.Rendered r = WebFetcher.render(ctx, pageUrl, 30000);
        Parser.Series s = Parser.parseSeriesPage(r.html, pageUrl);
        try { s.chapters = fromCollected(ctx, pageUrl, r.collected, s.chapters); } catch (Exception ignored) { }
        return s;
    }

    /** Veri adresinden metin okur; bot korumasına takılırsa gizli tarayıcıdan okur. */
    static String json(Context ctx, String url, String referer) throws IOException {
        IOException first = null;
        try {
            HttpURLConnection c = Net.open(ctx, url);
            try {
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", WebFetcher.UA);
                c.setRequestProperty("Accept", "application/json, text/plain, */*");
                c.setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.6");
                if (referer != null) c.setRequestProperty("Referer", referer);
                int code = c.getResponseCode();
                if (code != 200) throw new IOException("HTTP " + code);
                String body = Net.readAll(c.getInputStream()).trim();
                if (body.startsWith("{") || body.startsWith("[")) return body;
                first = new IOException("veri yerine sayfa geldi");
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            first = e;
        }
        try {
            String html = WebFetcher.fetchText(ctx, url, 25000).trim();
            if (html.startsWith("{") || html.startsWith("[")) return html;
        } catch (IOException e) {
            if (first == null) first = e;
        }
        throw first != null ? first : new IOException("veri okunamadı");
    }
}
