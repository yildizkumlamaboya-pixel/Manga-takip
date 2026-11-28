package com.yildiz.mangatakip;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Bölüm listesini sayfada değil kendi API'sinde tutan siteler.
 * Bu sitelerde sayfa bölümleri sonradan (JavaScript ile) yükler, bölüm adresleri de seri adresinin
 * altında değildir; genel ayrıştırıcı bölüm bulamaz. Burada doğrudan API okunur.
 *
 *  mangaportali.com
 *    /api/series/{seri}                          -> başlık, kapak
 *    /api/series/{seri}/chapters?page=&pageSize= -> bölümler (sayfalı)
 *    /api/series/{seri}/chapters/{bölüm}         -> sayfa resimleri
 *    okuma adresi: /reader/{seri}/{bölüm}
 */
final class SiteApi {
    private SiteApi() { }

    private static final String UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36";

    static boolean supports(String url) {
        try {
            String h = new URL(url).getHost().toLowerCase(Locale.ROOT);
            return h.equals("mangaportali.com") || h.endsWith(".mangaportali.com");
        } catch (Exception e) { return false; }
    }

    private static String origin(URL u) { return u.getProtocol() + "://" + u.getAuthority(); }

    /** /series/{slug} ya da /reader/{slug}/... adresinden seri adını çıkarır. */
    static String seriesSlug(String url) {
        try {
            String[] p = new URL(url).getPath().split("/");
            List<String> seg = new ArrayList<>();
            for (String s : p) if (!s.isEmpty()) seg.add(s);
            if (seg.size() >= 2 && (seg.get(0).equals("series") || seg.get(0).equals("reader"))) return seg.get(1);
        } catch (Exception ignored) { }
        return null;
    }

    /** Seri bilgisi ve tüm (kilitsiz) bölümler. */
    static Parser.Series series(Context ctx, String url) throws IOException {
        URL u = new URL(url);
        String slug = seriesSlug(url);
        if (slug == null) throw new IOException("seri adresi anlaşılamadı");
        String base = origin(u);
        Parser.Series s = new Parser.Series();
        try {
            JSONObject info = json(ctx, base + "/api/series/" + slug, url);
            String t = info.optString("title", "").trim();
            if (!t.isEmpty()) s.title = t;
            String cover = info.optString("coverImageUrl", "").trim();
            if (!cover.isEmpty() && !"null".equals(cover)) s.cover = new URL(u, cover).toString();
        } catch (Exception ignored) { /* başlık olmadan da bölümler yeter */ }

        java.util.Map<Double, Parser.Chapter> byNum = new java.util.LinkedHashMap<>();
        int totalPages = 1;
        for (int page = 1; page <= totalPages && page <= 60; page++) {
            JSONObject r = json(ctx, base + "/api/series/" + slug + "/chapters?page=" + page + "&pageSize=100", url);
            totalPages = Math.max(1, r.optInt("totalPages", 1));
            JSONArray items = r.optJSONArray("items");
            if (items == null) break;
            for (int i = 0; i < items.length(); i++) {
                JSONObject c = items.optJSONObject(i);
                if (c == null || c.optBoolean("isChapterLocked", false)) continue;
                String cs = c.optString("slug", "");
                if (cs.isEmpty()) continue;
                double num = c.optDouble("number", Double.NaN);
                if (Double.isNaN(num)) {
                    Double n = Parser.numFromText(c.optString("title", ""));
                    if (n == null) n = Parser.numFromPath(cs);
                    if (n == null) continue;
                    num = n;
                }
                if (byNum.containsKey(num)) continue;
                String label = c.optString("title", "").trim();
                byNum.put(num, new Parser.Chapter(num, base + "/reader/" + slug + "/" + cs,
                    label.isEmpty() ? "Bölüm " + (num == Math.rint(num) ? String.valueOf((long) num) : String.valueOf(num)) : label));
            }
        }
        s.chapters = new ArrayList<>(byNum.values());
        s.chapters.sort((a, b) -> Double.compare(b.num, a.num));
        return s;
    }

    /** Bölümün sayfa resimleri (çevrimdışı indirme için). Desteklenmiyorsa boş liste. */
    static List<String> pages(Context ctx, String chapterUrl) {
        List<String> out = new ArrayList<>();
        if (!supports(chapterUrl)) return out;
        try {
            URL u = new URL(chapterUrl);
            String[] seg = u.getPath().replaceAll("^/+|/+$", "").split("/");
            if (seg.length < 3 || !seg[0].equals("reader")) return out;
            JSONObject r = json(ctx, origin(u) + "/api/series/" + seg[1] + "/chapters/" + seg[2], chapterUrl);
            JSONArray pages = r.optJSONArray("pages");
            if (pages == null) return out;
            List<JSONObject> list = new ArrayList<>();
            for (int i = 0; i < pages.length(); i++) if (pages.optJSONObject(i) != null) list.add(pages.optJSONObject(i));
            list.sort((a, b) -> Integer.compare(a.optInt("index"), b.optInt("index")));
            for (JSONObject p : list) {
                String img = p.optString("imageUrl", "");
                if (!img.isEmpty()) out.add(new URL(u, img).toString());
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** API'den JSON okur; bot korumasına takılırsa görünmez tarayıcıdan okur. */
    static JSONObject json(Context ctx, String apiUrl, String referer) throws IOException {
        String body = null;
        IOException first = null;
        try {
            HttpURLConnection c = Net.open(ctx, apiUrl);
            try {
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "application/json, text/plain, */*");
                c.setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.6");
                c.setRequestProperty("Referer", referer);
                int code = c.getResponseCode();
                if (code != 200) throw new IOException("HTTP " + code);
                body = Net.readAll(c.getInputStream());
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            first = e;
        }
        JSONObject o = body == null ? null : parse(body);
        if (o != null) return o;
        // Bot koruması ya da beklenmedik yanıt: sitenin kendi tarayıcı oturumuyla dene
        try {
            String html = WebFetcher.fetch(ctx, apiUrl, 25000);
            o = parse(Parser.decodeEntities(html.replaceAll("(?s)<[^>]+>", "")));
            if (o != null) return o;
        } catch (IOException e) {
            if (first == null) first = e;
        }
        throw first != null ? first : new IOException("site verisi okunamadı");
    }

    private static JSONObject parse(String body) {
        if (body == null) return null;
        int a = body.indexOf('{'), b = body.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        try { return new JSONObject(body.substring(a, b + 1)); } catch (Exception e) { return null; }
    }
}
