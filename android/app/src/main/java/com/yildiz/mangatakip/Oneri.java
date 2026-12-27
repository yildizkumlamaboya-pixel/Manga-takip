package com.yildiz.mangatakip;

import android.content.Context;
import android.webkit.CookieManager;
import android.webkit.WebSettings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manga önerileri: okuduğun sitelerin ana sayfa / popüler / güncel listelerini tarar, aday serileri toplar,
 * yapay zekâ (Gemini) okuduklarına göre seçer; her öneri için özet, türler, kapak ve bölüm listesi alır.
 * Sonuç oneri.json'a yazılır, arayüz oneriStatus() ile okur.
 */
final class Oneri {
    private Oneri() { }

    static volatile boolean busy = false;
    static volatile String step = "";
    private static volatile String error = null;

    private static final int PICKS = 15;
    private static final int ASK = 40;       // yapay zekâdan fazlasını iste, kısa seriler elenecek
    private static final int MIN_CH = 45;    // en az bölüm sayısı

    static File file(Context c) { return new File(c.getFilesDir(), "oneri.json"); }

    /** {"busy":..,"step":"..","error":..,"at":..,"items":[...]} */
    static String status(Context c) {
        JSONObject o = new JSONObject();
        try {
            File f = file(c);
            if (f.isFile()) o = new JSONObject(Offline.readFile(f));
            o.put("busy", busy);
            o.put("step", step);
            if (error != null) o.put("error", error);
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** series: [{url,title,shelf}] (okuduğun seriler), dismissed: gizlenen adresler */
    static synchronized void start(Context ctx, String seriesJson, String dismissedJson) {
        if (busy) return;
        busy = true;
        error = null;
        step = "Başlıyor…";
        final Context c = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                run(c, new JSONArray(seriesJson), dismissedJson == null || dismissedJson.isEmpty() ? new JSONArray() : new JSONArray(dismissedJson));
            } catch (Throwable t) {
                error = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                Kayit.add("Öneri hatası: " + error);
            } finally {
                busy = false;
                step = "";
            }
        }, "oneri").start();
    }

    // ------------------------------------------------------------------ yardımcılar

    static String norm(String u) {
        try {
            URL x = new URL(u.trim());
            String host = x.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
            String path = x.getPath().replaceAll("/+$", "");
            return host + path.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return u.trim().toLowerCase(Locale.ROOT).replaceAll("/+$", "");
        }
    }

    private static String get(Context c, String url) {
        try {
            HttpURLConnection h = Net.open(c, url);
            try {
                h.setConnectTimeout(12000);
                h.setReadTimeout(15000);
                h.setInstanceFollowRedirects(true);
                h.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(c));
                h.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");
                String ck = null;
                try { ck = CookieManager.getInstance().getCookie(url); } catch (Exception ignored) { }
                if (ck != null) h.setRequestProperty("Cookie", ck);
                if (h.getResponseCode() != 200) return null;
                String t = Net.readAll(h.getInputStream());
                // bot koruması sayfası
                if (t.contains("cf-browser-verification") || t.contains("challenge-platform") || t.contains("Just a moment")) return null;
                return t;
            } finally {
                h.disconnect();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** Önce düz indirme, olmazsa görünmez tarayıcı (bot korumalı siteler). */
    private static String fetch(Context c, String url, boolean allowWeb) {
        String t = get(c, url);
        if ((t == null || t.length() < 2000) && allowWeb) {
            try { t = WebFetcher.fetch(c, url, 25000); } catch (Exception ignored) { }
        }
        return t;
    }

    private static String strip(String html) {
        if (html == null) return "";
        String t = html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ")
            .replaceAll("(?is)<br\\s*/?>", "\n").replaceAll("(?is)</p>", "\n").replaceAll("(?s)<[^>]+>", " ");
        t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'").replace("&#39;", "'")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&rsquo;", "'").replace("&lsquo;", "'").replace("&hellip;", "…")
            .replace("&ldquo;", "\"").replace("&rdquo;", "\"").replace("&#8217;", "'").replace("&#8230;", "…");
        return t.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\s*\\n\\s*", "\n").trim();
    }

    private static final Pattern A = Pattern.compile("<a\\s[^>]*?href\\s*=\\s*[\"']([^\"'#]+)[\"'][^>]*>(.*?)</a>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TITLE_ATTR = Pattern.compile("\\btitle\\s*=\\s*[\"']([^\"']{2,150})[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern IMG = Pattern.compile("<img\\s[^>]*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern IMG_SRC = Pattern.compile("\\b(?:data-src|data-lazy-src|data-original|src)\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern IMG_ALT = Pattern.compile("\\balt\\s*=\\s*[\"']([^\"']{2,150})[\"']", Pattern.CASE_INSENSITIVE);
    private static final Set<String> BAD_SLUGS = new HashSet<>(java.util.Arrays.asList(
        "page", "feed", "genre", "genres", "tag", "tags", "author", "artist", "list", "az-list", "a-z", "category", "kategori",
        "tur", "turler", "type", "status", "search", "arama", "latest", "popular", "new", "random", "rss", "bookmark", "bookmarks"));

    private static final class Cand {
        String url, title, cover, site;
        int hits;
        String reason = "";
        String kind = "";   // yapay zekânın bildiği tür: manhwa / manhua / manga
        Boolean color = null; // yapay zekâya göre renkli mi
    }

    /** Bir sayfadaki seri bağlantılarını çıkarır (aynı site, aynı klasör yapısı: /manga/slug/). */
    private static void extract(String html, String pageUrl, String host, String prefix, Map<String, Cand> out, Set<String> skip) {
        URL base;
        try { base = new URL(pageUrl); } catch (Exception e) { return; }
        Matcher m = A.matcher(html);
        while (m.find()) {
            String href = m.group(1).trim();
            URL u;
            try { u = new URL(base, href); } catch (Exception e) { continue; }
            String h = u.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
            if (!h.equals(host)) continue;
            String[] seg = u.getPath().replaceAll("^/+|/+$", "").split("/");
            if (seg.length != 2 || !seg[0].equalsIgnoreCase(prefix)) continue;
            String slug = seg[1].toLowerCase(Locale.ROOT);
            if (slug.isEmpty() || BAD_SLUGS.contains(slug) || slug.matches("\\d+")) continue;
            if (slug.contains("bolum") || slug.contains("chapter") || slug.contains("episode")) continue;
            String full = u.getProtocol() + "://" + u.getHost() + "/" + seg[0] + "/" + seg[1] + "/";
            String key = norm(full);
            if (skip.contains(key)) continue;
            String inner = m.group(2);
            String title = null;
            Matcher ta = TITLE_ATTR.matcher(m.group(0).substring(0, Math.min(m.group(0).length(), m.group(0).indexOf('>') + 1)));
            if (ta.find()) title = ta.group(1);
            String txt = strip(inner).replace('\n', ' ').trim();
            if ((title == null || title.isEmpty()) && txt.length() >= 2 && txt.length() <= 120) title = txt;
            String cover = null;
            Matcher im = IMG.matcher(inner);
            if (im.find()) {
                Matcher s = IMG_SRC.matcher(im.group(0));
                while (s.find()) { String v = s.group(1); if (!v.startsWith("data:")) { cover = v; break; } }
                if (title == null) { Matcher al = IMG_ALT.matcher(im.group(0)); if (al.find()) title = al.group(1); }
            }
            Cand cd = out.get(key);
            if (cd == null) {
                cd = new Cand();
                cd.url = full;
                cd.site = host;
                out.put(key, cd);
            }
            cd.hits++;
            if (title != null) {
                title = strip(title).trim();
                boolean generic = title.matches("(?i).*(b[öo]l[üu]m|chapter|ch\\.|oku|read|devam|more|daha).*") && title.length() < 25;
                if (!generic && (cd.title == null || cd.title.length() < 3)) cd.title = title;
            }
            if (cd.cover == null && cover != null) {
                try { cd.cover = new URL(base, cover).toString(); } catch (Exception ignored) { }
            }
        }
    }

    // ------------------------------------------------------------------ ana iş

    private static void run(Context c, JSONArray series, JSONArray dismissed) throws Exception {
        // okuduğun seriler, siteler
        Set<String> skip = new HashSet<>();
        for (int i = 0; i < dismissed.length(); i++) skip.add(norm(dismissed.optString(i)));
        List<String> liked = new ArrayList<>();
        Map<String, String> sites = new LinkedHashMap<>(); // host → klasör (manga, series, seri…)
        Map<String, String> roots = new HashMap<>();
        Map<String, Integer> siteCount = new HashMap<>();
        for (int i = 0; i < series.length(); i++) {
            JSONObject s = series.getJSONObject(i);
            String url = s.optString("url");
            skip.add(norm(url));
            String t = s.optString("title", "");
            if (!t.isEmpty() && !t.startsWith("http")) liked.add(t + (s.optString("shelf").equals("done") ? " (bitirdi)" : ""));
            try {
                URL u = new URL(url);
                String host = u.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
                String[] seg = u.getPath().replaceAll("^/+|/+$", "").split("/");
                if (seg.length < 2) continue;
                sites.put(host, seg[0]);
                roots.put(host, u.getProtocol() + "://" + u.getHost());
                siteCount.put(host, siteCount.getOrDefault(host, 0) + 1);
            } catch (Exception ignored) { }
        }
        if (sites.isEmpty()) throw new Exception("Önce listene birkaç manga ekle");
        // en çok okuduğun siteler önce (en fazla 12)
        List<String> hosts = new ArrayList<>(sites.keySet());
        hosts.sort((a, b) -> siteCount.getOrDefault(b, 0) - siteCount.getOrDefault(a, 0));
        if (hosts.size() > 12) hosts = hosts.subList(0, 12);

        // 1) siteleri tara
        Map<String, Cand> all = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
        final int[] done = {0};
        final int total = hosts.size();
        step = "Siteler taranıyor 0/" + total;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> fs = new ArrayList<>();
        for (String host : hosts) {
            final String prefix = sites.get(host), root = roots.get(host);
            fs.add(pool.submit(() -> {
                Map<String, Cand> mine = new LinkedHashMap<>();
                String[] pages = {
                    root + "/", root + "/" + prefix + "/", root + "/" + prefix + "/?order=popular",
                    root + "/" + prefix + "/?m_orderby=views", root + "/" + prefix + "/?order=update"
                };
                for (int k = 0; k < pages.length; k++) {
                    String html = fetch(c, pages[k], k == 0); // görünmez tarayıcı sadece ana sayfa için (yavaş)
                    if (html != null) extract(html, pages[k], host, prefix, mine, skip);
                }
                // her siteden en çok görünen 40 aday
                List<Cand> l = new ArrayList<>(mine.values());
                l.sort((a, b) -> b.hits - a.hits);
                for (int k = 0; k < l.size() && k < 40; k++) {
                    Cand cd = l.get(k);
                    if (cd.title == null || cd.title.length() < 2) continue;
                    all.put(norm(cd.url), cd);
                }
                synchronized (done) { done[0]++; step = "Siteler taranıyor " + done[0] + "/" + total; }
            }));
        }
        pool.shutdown();
        for (Future<?> f : fs) { try { f.get(90, TimeUnit.SECONDS); } catch (Exception ignored) { } }
        pool.shutdownNow();
        List<Cand> cands = new ArrayList<>(all.values());
        Kayit.add("Öneri: " + hosts.size() + " site tarandı, " + cands.size() + " aday");
        if (cands.isEmpty()) throw new Exception("Sitelerde yeni seri bulunamadı (siteler engelliyor olabilir)");
        cands.sort((a, b) -> b.hits - a.hits);
        if (cands.size() > 260) cands = new ArrayList<>(cands.subList(0, 260));

        // 2) yapay zekâ seçsin (okuduklarına göre)
        List<Cand> picks = new ArrayList<>();
        boolean ai = !TrPrefs.key(c).isEmpty();
        if (ai) {
            step = "Yapay zekâ senin için seçiyor…";
            try {
                StringBuilder p = new StringBuilder();
                p.append("You are a manga/manhwa/manhua recommendation expert. The user reads Turkish manga sites.\n")
                 .append("Series the user follows (their taste):\n");
                for (int i = 0; i < liked.size() && i < 120; i++) p.append("- ").append(liked.get(i)).append('\n');
                p.append("\nCandidate series found on the sites the user reads (index. title [site]):\n");
                for (int i = 0; i < cands.size(); i++) p.append(i).append(". ").append(cands.get(i).title).append(" [").append(cands.get(i).site).append("]\n");
                p.append("\nPick the ").append(ASK).append(" candidates this user will most likely enjoy, based on genre, tone and themes of what they follow ")
                 .append("(use your knowledge of these titles). Prefer variety; avoid near-duplicates of the same series. ")
                 .append("IMPORTANT STYLE: the user reads FULL-COLOR vertical webtoons (Korean manhwa and Chinese manhua) with high-quality, modern, ")
                 .append("detailed art like the series they follow. NEVER pick black-and-white series; colored Japanese manga is fine. Prefer polished, good-looking art. ")
                 .append("Only pick long-running series with at least ").append(MIN_CH).append(" chapters; order picks from best to worst match. ")
                 .append("For each pick give \"kind\" (manhwa, manhua or manga), \"color\" (true if the series is published in full color) and write ONE short reason in natural TURKISH (max 20 words), mentioning a similar series they follow when possible, ")
                 .append("e.g. \"Magic Emperor'u sevdiysen: intikam ve güç kazanma hikâyesi.\"\n")
                 .append("Answer ONLY with JSON: {\"picks\":[{\"i\":0,\"kind\":\"manhwa\",\"color\":true,\"reason\":\"...\"}]}");
                String txt = Ceviri.askGemini(c, p.toString(), 90000);
                int s = txt.indexOf('{'), e = txt.lastIndexOf('}');
                JSONArray arr = new JSONObject(txt.substring(s, e + 1)).optJSONArray("picks");
                Set<Integer> used = new HashSet<>();
                if (arr != null) for (int k = 0; k < arr.length() && picks.size() < ASK; k++) {
                    JSONObject it = arr.optJSONObject(k);
                    if (it == null) continue;
                    int i = it.optInt("i", -1);
                    if (i < 0 || i >= cands.size() || !used.add(i)) continue;
                    Cand cd = cands.get(i);
                    cd.reason = it.optString("reason", "");
                    cd.kind = it.optString("kind", "").toLowerCase(Locale.ROOT);
                    if (it.has("color")) cd.color = it.optBoolean("color", true);
                    if (Boolean.FALSE.equals(cd.color)) continue;   // siyah-beyaz değil
                    picks.add(cd);
                }
            } catch (Exception e) {
                Kayit.add("Öneri: yapay zekâ seçemedi (" + e.getMessage() + "), popüler olanlar gösteriliyor");
                ai = false;
            }
        }
        if (picks.isEmpty()) {
            for (Cand cd : cands) {
                if (picks.size() >= ASK) break;
                cd.reason = "Okuduğun sitede (" + cd.site + ") şu an popüler.";
                picks.add(cd);
            }
        }

        // 3) her öneri için özet, türler, bölümler
        step = "Özetler alınıyor 0/" + picks.size();
        final JSONObject[] items = new JSONObject[picks.size()];
        final int[] got = {0};
        ExecutorService pool2 = Executors.newFixedThreadPool(4);
        List<Future<?>> fs2 = new ArrayList<>();
        for (int k = 0; k < picks.size(); k++) {
            final int idx = k;
            final Cand cd = picks.get(k);
            fs2.add(pool2.submit(() -> {
                try { items[idx] = details(c, cd); } catch (Exception ignored) { }
                synchronized (got) { got[0]++; step = "Özetler alınıyor " + got[0] + "/" + items.length; }
            }));
        }
        pool2.shutdown();
        for (Future<?> f : fs2) { try { f.get(90, TimeUnit.SECONDS); } catch (Exception ignored) { } }
        pool2.shutdownNow();

        // 4) yabancı dildeki özetleri Türkçeye çevir
        List<JSONObject> res = new ArrayList<>();
        int kisa = 0;
        for (JSONObject o : items) {
            if (o == null) continue;
            // en az 45 bölüm: kısa ya da bölümü okunamayan seriler önerilmez
            if (o.optInt("count", 0) < MIN_CH) { kisa++; continue; }
            if (bw(o)) { kisa++; continue; }   // siyah-beyaz manga önerilmez
            if (res.size() < PICKS) res.add(o);
        }
        Kayit.add("Öneri: " + kisa + " seri elendi (kısa ya da siyah-beyaz manga)");
        if (res.isEmpty()) throw new Exception("En az " + MIN_CH + " bölümlü öneri bulunamadı, tekrar dene");
        List<String> foreign = new ArrayList<>();
        List<JSONObject> fItems = new ArrayList<>();
        for (JSONObject o : res) {
            String sum = o.optString("summary", "");
            if (sum.length() > 20 && !Ceviri.turkish(sum)) { foreign.add(sum); fItems.add(o); }
        }
        if (!foreign.isEmpty()) {
            step = "Özetler Türkçeye çevriliyor…";
            List<String> tr = Ceviri.translatePlain(c, foreign);
            for (int k = 0; k < fItems.size() && k < tr.size(); k++) if (tr.get(k) != null && !tr.get(k).isEmpty()) fItems.get(k).put("summary", tr.get(k));
        }

        JSONObject out = new JSONObject();
        out.put("at", System.currentTimeMillis());
        out.put("ai", ai);
        out.put("v", 4);
        JSONArray arr = new JSONArray();
        for (JSONObject o : res) arr.put(o);
        out.put("items", arr);
        File f = file(c);
        File tmp = new File(f.getPath() + ".tmp");
        Offline.writeFile(tmp, out.toString());
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
        Kayit.add("Öneri: " + res.size() + " seri hazır" + (ai ? " (yapay zekâ)" : ""));
    }

    private static final Pattern SUMMARY = Pattern.compile(
        "<(div|p|section)[^>]*(?:class|id)\\s*=\\s*[\"'][^\"']*(summary__content|description-summary|entry-content|synopsis|summary|desc|sinopsis|ozet|aciklama)[^\"']*[\"'][^>]*>(.*?)</\\1>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern GENRE = Pattern.compile("<a\\s[^>]*href\\s*=\\s*[\"'][^\"']*/(?:manga-genre|genres?|tur|turler|kategori|category)/[^\"']*[\"'][^>]*>(.*?)</a>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern TYPE_LABEL = Pattern.compile(
        "(?:type|tip|tipi|türü|format)\\s*:?\\s*(?:</[a-z0-9]+>\\s*|<[a-z0-9]+[^>]*>\\s*){0,6}:?\\s*(manhwa|manhua|manga|webtoon|comic)\\b",
        Pattern.CASE_INSENSITIVE);

    /** "manhwa", "manhua", "manga" (siyah-beyaz Japon) ya da "" (bilinmiyor). */
    static String kindOf(String html, JSONArray genres) {
        for (int i = 0; i < genres.length(); i++) {
            String g = fold(genres.optString(i));
            if (g.equals("manhwa") || g.equals("webtoon") || g.contains("renkli") || g.contains("full color")) return "manhwa";
            if (g.equals("manhua")) return "manhua";
        }
        Matcher m = TYPE_LABEL.matcher(html);
        if (m.find()) {
            String k = m.group(1).toLowerCase(Locale.ROOT);
            if (k.equals("webtoon") || k.equals("comic")) return "manhwa";
            return k;
        }
        for (int i = 0; i < genres.length(); i++) if (fold(genres.optString(i)).equals("manga")) return "manga";
        return "";
    }

    /** Siyah-beyaz mı: önce bölümün gerçek sayfa resimlerine bakılır; bakılamadıysa yapay zekânın dediği. */
    static boolean bw(JSONObject o) { return o.has("color") && !o.optBoolean("color", true); }

    /** Bölümün ortadaki birkaç sayfasını küçültüp renkli piksel oranına bakar. null: bakılamadı. */
    static Boolean colorCheck(Context c, String chapterUrl) {
        List<String> imgs = null;
        try { if (SiteApi.supports(chapterUrl)) imgs = SiteApi.pages(c, chapterUrl); } catch (Exception ignored) { }
        try { if (imgs == null || imgs.size() < 3) imgs = Offline.grabFast(c, chapterUrl); } catch (Exception ignored) { }
        if (imgs == null || imgs.size() < 2) return null;
        int n = imgs.size();
        // kapak ve emeği geçenler sayfası renkli olabilir: baştan ve sondan uzak sayfalar
        int[] at = n >= 6 ? new int[]{n / 4, n / 2, (3 * n) / 4} : new int[]{n / 2, Math.max(0, n / 2 - 1)};
        int ok = 0, colored = 0;
        for (int i : at) {
            Double f = colorFraction(c, imgs.get(i), chapterUrl);
            if (f == null) continue;
            ok++;
            if (f > 0.08) colored++;
        }
        if (ok == 0) return null;
        return colored * 2 >= ok;
    }

    private static Double colorFraction(Context c, String img, String referer) {
        try {
            HttpURLConnection h = Net.open(c, img);
            try {
                h.setConnectTimeout(12000);
                h.setReadTimeout(20000);
                h.setInstanceFollowRedirects(true);
                h.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(c));
                h.setRequestProperty("Referer", referer);
                h.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
                if (h.getResponseCode() != 200) return null;
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                java.io.InputStream in = h.getInputStream();
                byte[] buf = new byte[16384];
                int r0;
                while ((r0 = in.read(buf)) > 0) { bo.write(buf, 0, r0); if (bo.size() > 15_000_000) return null; }
                byte[] b = bo.toByteArray();
                android.graphics.BitmapFactory.Options op = new android.graphics.BitmapFactory.Options();
                op.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, op);
                if (op.outWidth <= 0 || op.outHeight <= 0) return null;
                int ss = 1;
                while (op.outWidth / (ss * 2) >= 160 || op.outHeight / (ss * 2) >= 2000) ss *= 2;
                op.inJustDecodeBounds = false;
                op.inSampleSize = ss;
                android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, op);
                if (bm == null) return null;
                int w = bm.getWidth(), hh = bm.getHeight(), tot = 0, col = 0;
                int[] px = new int[w * hh];
                bm.getPixels(px, 0, w, 0, 0, w, hh);
                bm.recycle();
                int step = Math.max(1, px.length / 20000);
                for (int k = 0; k < px.length; k += step) {
                    int p = px[k];
                    int r = (p >> 16) & 255, g = (p >> 8) & 255, bl = p & 255;
                    int mx = Math.max(r, Math.max(g, bl)), mn = Math.min(r, Math.min(g, bl));
                    tot++;
                    // belirgin renk: koyu değil ve kanallar arası fark büyük (gri/sepya değil)
                    if (mx > 40 && mx - mn > 45 && (mx - mn) * 100 / mx > 25) col++;
                }
                return tot == 0 ? null : (double) col / tot;
            } finally {
                h.disconnect();
            }
        } catch (Throwable e) {
            return null;
        }
    }


    /** start konumundaki <tag ...> ile eşleşen kapanış etiketine kadar olan HTML. */
    private static String block(String html, int start, String tag) {
        Pattern p = Pattern.compile("<(/?)" + tag + "\\b[^>]*>", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(html);
        int depth = 0;
        int pos = start;
        while (m.find(pos)) {
            if (m.group(1).isEmpty()) depth++; else depth--;
            pos = m.end();
            if (depth <= 0) return html.substring(start, m.end());
            if (pos - start > 60000) break;
        }
        return html.substring(start, Math.min(html.length(), start + 8000));
    }

    private static JSONObject details(Context c, Cand cd) throws Exception {
        Parser.Series s = null;
        String html = null;
        try {
            if (SiteApi.supports(cd.url)) s = SiteApi.series(c, cd.url);
        } catch (Exception ignored) { }
        html = fetch(c, cd.url, true);
        if (s == null && html != null) {
            try { s = Parser.parseSeriesPage(html, cd.url); } catch (Exception ignored) { }
        }
        JSONObject o = new JSONObject();
        o.put("url", cd.url);
        o.put("site", cd.site);
        o.put("reason", cd.reason);
        String title = s != null && s.title != null && s.title.length() > 1 ? s.title : cd.title;
        o.put("title", title);
        String cover = s != null && s.cover != null ? s.cover : cd.cover;
        if (cover != null) o.put("cover", cover);
        // özet
        String sum = "";
        if (html != null) {
            Matcher m = SUMMARY.matcher(html);
            while (m.find()) {
                // iç içe etiketleri sayarak bloğun tamamını al (yalnızca ilk paragraf değil)
                String t = strip(block(html, m.start(), m.group(1)));
                t = t.replaceAll("(?i)\\s*(devamını oku|daha fazla göster|daha fazla|show more|read more|devamı)\\s*$", "").trim();
                if (t.length() > 40 && t.length() < 6000) { sum = t; break; }
            }
            String d = Parser.meta(html, "og:description");
            String d2 = Parser.meta(html, "description");
            if (d2 != null && (d == null || d2.length() > d.length())) d = d2;
            if (d != null) {
                d = strip(d);
                // meta açıklama daha uzunsa (blok kısaltılmışsa) onu kullan
                if (sum.isEmpty() || (d.length() > sum.length() + 20 && !d.endsWith("...") && !d.endsWith("…"))) sum = d;
            }
        }
        if (sum.length() > 4000) sum = sum.substring(0, 4000).replaceAll("\\s+\\S*$", "") + "…";
        o.put("summary", sum);
        // türler
        JSONArray genres = new JSONArray();
        if (html != null) {
            Set<String> seen = new HashSet<>();
            Matcher g = GENRE.matcher(html);
            while (g.find() && genres.length() < 6) {
                String t = strip(g.group(1)).replace('\n', ' ').trim();
                if (t.length() < 2 || t.length() > 25 || !seen.add(t.toLowerCase(Locale.ROOT))) continue;
                genres.put(t);
            }
        }
        o.put("genres", genres);
        // tür: sayfadaki Tip/Type bilgisi ya da etiketlerden; bilinmiyorsa yapay zekânın dediği
        String kind = html == null ? "" : kindOf(html, genres);
        if (kind.isEmpty() && cd.kind != null) kind = cd.kind;
        o.put("kind", kind);
        // bölümler (1. bölümü okuyucuda açmak için)
        JSONArray chs = new JSONArray();
        double first = Double.MAX_VALUE;
        if (s != null) {
            for (Parser.Chapter ch : s.chapters) {
                JSONArray pair = new JSONArray();
                pair.put(ch.num);
                pair.put(ch.url);
                chs.put(pair);
                if (ch.num < first) first = ch.num;
            }
        }
        o.put("chapters", chs);
        o.put("count", chs.length());
        if (first != Double.MAX_VALUE) o.put("first", first);
        // renkli mi? "Manga" yazan renkli seriler de var: sayfaların kendisine bak
        Boolean col = null;
        if (s != null && !s.chapters.isEmpty()) {
            // ilk bölüm bazen tanıtım için renkli basılır: 3. bölüme bak
            List<Parser.Chapter> asc = new ArrayList<>(s.chapters);
            asc.sort((a, b) -> Double.compare(a.num, b.num));
            col = colorCheck(c, asc.get(Math.min(asc.size() - 1, 2)).url);
        }
        if (col == null) col = cd.color;
        if (col != null) o.put("color", col.booleanValue());
        return o;
    }

    // ------------------------------------------------------------------ arama (isim ve/veya tür)

    static volatile boolean aBusy = false;
    static volatile String aStep = "";
    private static volatile String aError = null;

    static File aFile(Context c) { return new File(c.getFilesDir(), "arama.json"); }

    static String searchStatus(Context c) {
        JSONObject o = new JSONObject();
        try {
            File f = aFile(c);
            if (f.isFile()) o = new JSONObject(Offline.readFile(f));
            o.put("busy", aBusy);
            o.put("step", aStep);
            if (aError != null) o.put("error", aError);
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** query: aranan isim (boş olabilir), genre: "Aksiyon|Action" gibi eş adlar (boş olabilir). */
    static synchronized void searchStart(Context ctx, String seriesJson, String query, String genre) {
        if (aBusy) return;
        aBusy = true;
        aError = null;
        aStep = "Başlıyor…";
        final Context c = ctx.getApplicationContext();
        final String q = query == null ? "" : query.trim();
        final String g = genre == null ? "" : genre.trim();
        new Thread(() -> {
            try {
                search(c, new JSONArray(seriesJson), q, g);
            } catch (Throwable t) {
                aError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                Kayit.add("Arama hatası: " + aError);
            } finally {
                aBusy = false;
                aStep = "";
            }
        }, "arama").start();
    }

    /** Türkçe harfleri sadeleştir, küçült, harf/rakam dışını at. */
    static String fold(String t) {
        if (t == null) return "";
        String x = t.replace('İ', 'i').replace('I', 'ı').toLowerCase(new Locale("tr"))
            .replace('ı', 'i').replace('ğ', 'g').replace('ü', 'u').replace('ş', 's').replace('ö', 'o').replace('ç', 'c')
            .replace('â', 'a').replace('î', 'i').replace('û', 'u');
        return x.replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static boolean titleMatches(String title, String q) {
        String t = " " + fold(title) + " ";
        String f = fold(q);
        if (f.isEmpty()) return true;
        if (t.replace(" ", "").contains(f.replace(" ", ""))) return true;
        for (String w : f.split(" ")) if (!w.isEmpty() && !t.contains(w)) return false;
        return true;
    }

    private static final Pattern GENRE_LINK = Pattern.compile("<a\\s[^>]*href\\s*=\\s*[\"']([^\"']*/(?:manga-genre|genres?|tur|turler|kategori|category|tags?)/[^\"']+)[\"'][^>]*>(.*?)</a>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** Sitede seçilen türün sayfa adresini bul (önce sitedeki tür bağlantıları, sonra tahmin). */
    private static List<String> genrePages(Context c, String root, String prefix, String[] aliases) {
        Set<String> want = new HashSet<>();
        for (String a : aliases) { String f = fold(a); if (!f.isEmpty()) { want.add(f); want.add(f.replace(" ", "")); } }
        List<String> out = new ArrayList<>();
        for (String page : new String[]{root + "/" + prefix + "/", root + "/"}) {
            String html = fetch(c, page, page.equals(root + "/"));
            if (html == null) continue;
            Matcher m = GENRE_LINK.matcher(html);
            while (m.find()) {
                String name = fold(strip(m.group(2)).replaceAll("\\(?\\d[\\d.,]*\\)?\\s*$", ""));
                String slug = fold(m.group(1).replaceAll("/+$", "").replaceAll(".*/", "").replace('-', ' '));
                if (want.contains(name) || want.contains(name.replace(" ", "")) || want.contains(slug) || want.contains(slug.replace(" ", ""))) {
                    try {
                        String u = new URL(new URL(page), m.group(1)).toString();
                        if (!out.contains(u)) out.add(u);
                    } catch (Exception ignored) { }
                }
            }
            if (!out.isEmpty()) break;
        }
        if (out.isEmpty()) {
            String slug = fold(aliases[0]).replace(' ', '-');
            for (String d : new String[]{"manga-genre", "genres", "tur", "kategori"}) out.add(root + "/" + d + "/" + slug + "/");
        }
        return out;
    }

    private static void search(Context c, JSONArray series, String q, String genre) throws Exception {
        if (q.isEmpty() && genre.isEmpty()) throw new Exception("Bir isim yaz ya da tür seç");
        final String[] aliases = genre.isEmpty() ? new String[0] : genre.split("\\|");
        Map<String, String> sites = new LinkedHashMap<>();
        Map<String, String> roots = new HashMap<>();
        Map<String, Integer> siteCount = new HashMap<>();
        Set<String> mineSet = new HashSet<>();
        for (int i = 0; i < series.length(); i++) {
            String url = series.getJSONObject(i).optString("url");
            mineSet.add(norm(url));
            try {
                URL u = new URL(url);
                String host = u.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
                String[] seg = u.getPath().replaceAll("^/+|/+$", "").split("/");
                if (seg.length < 2) continue;
                sites.put(host, seg[0]);
                roots.put(host, u.getProtocol() + "://" + u.getHost());
                siteCount.put(host, siteCount.getOrDefault(host, 0) + 1);
            } catch (Exception ignored) { }
        }
        if (sites.isEmpty()) throw new Exception("Önce listene birkaç manga ekle");
        // en çok kullandığın siteler önce
        List<String> hosts = new ArrayList<>(sites.keySet());
        hosts.sort((a, b) -> siteCount.getOrDefault(b, 0) - siteCount.getOrDefault(a, 0));
        if (hosts.size() > 15) hosts = hosts.subList(0, 15);

        final Map<String, List<Cand>> perSite = new java.util.concurrent.ConcurrentHashMap<>();
        final int[] done = {0};
        final int total = hosts.size();
        aStep = "Siteler aranıyor 0/" + total;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> fs = new ArrayList<>();
        final Set<String> noSkip = new HashSet<>();
        for (String host : hosts) {
            final String prefix = sites.get(host), root = roots.get(host);
            fs.add(pool.submit(() -> {
                Map<String, Cand> found = new LinkedHashMap<>();
                try {
                    if (!q.isEmpty()) {
                        String enc = java.net.URLEncoder.encode(q, "UTF-8");
                        String[] pages = { root + "/?s=" + enc + "&post_type=wp-manga", root + "/?s=" + enc };
                        for (int k = 0; k < pages.length; k++) {
                            String html = fetch(c, pages[k], k == 0);
                            if (html == null) continue;
                            Map<String, Cand> tmp = new LinkedHashMap<>();
                            extract(html, pages[k], host, prefix, tmp, noSkip);
                            // sayfanın kenarındaki popüler listeleri ele: isim aramayla uyuşmalı
                            for (Map.Entry<String, Cand> e : tmp.entrySet())
                                if (e.getValue().title != null && titleMatches(e.getValue().title, q)) found.putIfAbsent(e.getKey(), e.getValue());
                            if (!found.isEmpty()) break;
                        }
                    } else {
                        for (String gp : genrePages(c, root, prefix, aliases)) {
                            String html = fetch(c, gp, false);
                            if (html == null) continue;
                            extract(html, gp, host, prefix, found, noSkip);
                            String p2 = gp.replaceAll("/?$", "/") + "page/2/";
                            String h2 = fetch(c, p2, false);
                            if (h2 != null) extract(h2, p2, host, prefix, found, noSkip);
                            if (found.size() >= 5) break;
                        }
                    }
                } catch (Exception ignored) { }
                List<Cand> l = new ArrayList<>();
                for (Cand cd : found.values()) if (cd.title != null && cd.title.length() >= 2) l.add(cd);
                if (q.isEmpty()) l.sort((a, b) -> b.hits - a.hits);
                perSite.put(host, l);
                synchronized (done) { done[0]++; aStep = "Siteler aranıyor " + done[0] + "/" + total; }
            }));
        }
        pool.shutdown();
        for (Future<?> f : fs) { try { f.get(120, TimeUnit.SECONDS); } catch (Exception ignored) { } }
        pool.shutdownNow();

        // en çok kullandığın siteden başlayarak sırayla birleştir
        List<Cand> picks = new ArrayList<>();
        int cap = q.isEmpty() ? 30 : 24, perCap = q.isEmpty() ? 10 : 6;
        for (String host : hosts) {
            List<Cand> l = perSite.get(host);
            if (l == null) continue;
            for (int k = 0; k < l.size() && k < perCap && picks.size() < cap; k++) picks.add(l.get(k));
        }
        Kayit.add("Arama: \"" + q + "\" " + genre + " → " + picks.size() + " sonuç");
        if (picks.isEmpty()) throw new Exception(q.isEmpty() ? "Bu türde seri bulunamadı" : "\"" + q + "\" bulunamadı");

        aStep = "Ayrıntılar alınıyor 0/" + picks.size();
        final JSONObject[] items = new JSONObject[picks.size()];
        final int[] got = {0};
        ExecutorService pool2 = Executors.newFixedThreadPool(4);
        List<Future<?>> fs2 = new ArrayList<>();
        for (int k = 0; k < picks.size(); k++) {
            final int idx = k;
            final Cand cd = picks.get(k);
            cd.reason = "";
            fs2.add(pool2.submit(() -> {
                try { items[idx] = details(c, cd); } catch (Exception ignored) { }
                synchronized (got) { got[0]++; aStep = "Ayrıntılar alınıyor " + got[0] + "/" + items.length; }
            }));
        }
        pool2.shutdown();
        for (Future<?> f : fs2) { try { f.get(90, TimeUnit.SECONDS); } catch (Exception ignored) { } }
        pool2.shutdownNow();

        Set<String> want = new HashSet<>();
        for (String a : aliases) want.add(fold(a));
        List<JSONObject> res = new ArrayList<>();
        for (JSONObject o : items) {
            if (o == null) continue;
            // isim + tür birlikte seçildiyse: türü tutmayanları ele (türü okunamayanlar kalır)
            if (!q.isEmpty() && !want.isEmpty()) {
                JSONArray gs = o.optJSONArray("genres");
                if (gs != null && gs.length() > 0) {
                    boolean ok = false;
                    for (int i = 0; i < gs.length(); i++) if (want.contains(fold(gs.optString(i)))) ok = true;
                    if (!ok) continue;
                }
            }
            // senin tarzın: siyah-beyaz Japon mangası gösterilmez
            if (q.isEmpty() && bw(o)) continue;
            res.add(o);
        }
        // yapay zekâ: senin okuduklarına göre sırala, siyah-beyaz / çizimi zayıf olanları ele
        if (res.size() > 1 && !TrPrefs.key(c).isEmpty()) {
            aStep = "Senin tarzına göre sıralanıyor…";
            try {
                StringBuilder p = new StringBuilder();
                p.append("The user reads FULL-COLOR webtoons (Korean manhwa / Chinese manhua) with high-quality modern art. Series they follow:\n");
                for (int i = 0; i < series.length() && i < 100; i++) {
                    String t = series.getJSONObject(i).optString("title", "");
                    if (!t.isEmpty() && !t.startsWith("http")) p.append("- ").append(t).append('\n');
                }
                p.append("\nSearch results (index. title):\n");
                for (int i = 0; i < res.size(); i++) p.append(i).append(". ").append(res.get(i).optString("title")).append('\n');
                p.append("\nUsing your knowledge of these titles, REMOVE black-and-white series (colored Japanese manga is fine)")
                 .append(q.isEmpty() ? " and series with weak/old-looking art" : "")
                 .append(", and order the rest from best to worst match for this user's taste and art-quality preference. ")
                 .append("Keep unknown titles near the end. Answer ONLY JSON: {\"order\":[3,0,5]}");
                String txt = Ceviri.askGemini(c, p.toString(), 60000);
                int s0 = txt.indexOf('{'), e0 = txt.lastIndexOf('}');
                JSONArray ord = new JSONObject(txt.substring(s0, e0 + 1)).optJSONArray("order");
                if (ord != null && ord.length() > 0) {
                    List<JSONObject> sorted = new ArrayList<>();
                    Set<Integer> used = new HashSet<>();
                    for (int k = 0; k < ord.length(); k++) {
                        int i = ord.optInt(k, -1);
                        if (i >= 0 && i < res.size() && used.add(i)) sorted.add(res.get(i));
                    }
                    // isimle aramada aranan seri yapay zekâ yüzünden kaybolmasın
                    if (!q.isEmpty()) for (int i = 0; i < res.size(); i++) if (!used.contains(i) && titleMatches(res.get(i).optString("title"), q)) sorted.add(res.get(i));
                    if (!sorted.isEmpty()) res = sorted;
                }
            } catch (Exception e) {
                Kayit.add("Arama: yapay zekâ sıralayamadı (" + e.getMessage() + ")");
            }
        }
        List<String> foreign = new ArrayList<>();
        List<JSONObject> fItems = new ArrayList<>();
        for (JSONObject o : res) {
            String sum = o.optString("summary", "");
            if (sum.length() > 20 && !Ceviri.turkish(sum)) { foreign.add(sum); fItems.add(o); }
        }
        if (!foreign.isEmpty()) {
            aStep = "Özetler Türkçeye çevriliyor…";
            try {
                List<String> tr = Ceviri.translatePlain(c, foreign);
                for (int k = 0; k < fItems.size() && k < tr.size(); k++) if (tr.get(k) != null && !tr.get(k).isEmpty()) fItems.get(k).put("summary", tr.get(k));
            } catch (Exception ignored) { }
        }
        JSONObject out = new JSONObject();
        out.put("at", System.currentTimeMillis());
        out.put("q", q);
        out.put("genre", aliases.length > 0 ? aliases[0] : "");
        JSONArray arr = new JSONArray();
        for (JSONObject o : res) arr.put(o);
        out.put("items", arr);
        File f = aFile(c);
        File tmp = new File(f.getPath() + ".tmp");
        Offline.writeFile(tmp, out.toString());
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
        if (res.isEmpty()) throw new Exception("Bu türde eşleşen sonuç yok");
    }
}
