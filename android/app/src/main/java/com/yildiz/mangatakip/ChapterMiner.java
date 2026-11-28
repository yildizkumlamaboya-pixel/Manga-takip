package com.yildiz.mangatakip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Siteyi tanımadan, sayfanın arka planda çektiği verilerden (JSON) bölüm listesini bulur.
 *
 * Gizli tarayıcı sayfayı açarken sitenin yaptığı veri isteklerini yakalar. Burada:
 *  1) Yanıtlarda "bölüm gibi" görünen diziler aranır (her öğede bölüm numarası + kimlik/adres).
 *  2) Bölüm adresi öğede yoksa, sayfada görünen bölüm bağlantılarından adres şablonu çıkarılır
 *     (ör. /reader/seri/{slug}).
 *  3) Veri sayfalıysa (totalPages, last_page, next ...) kalan sayfaların adresleri üretilir.
 *  4) Öğrenilen yol ("tarif") kaydedilir; sonraki kontroller tarayıcı açmadan doğrudan veriyi okur.
 *
 * Android'e bağlı değildir (yalnız org.json), bu yüzden bilgisayarda test edilebilir.
 */
final class ChapterMiner {
    private ChapterMiner() { }

    /** Yakalanan bir veri yanıtı. */
    static final class Capture {
        final String url;
        final String body;
        Capture(String url, String body) { this.url = url; this.body = body; }
    }

    /** Öğrenilen yol: bir dahaki sefere tarayıcısız okumak için. */
    static final class Recipe {
        String api;        // ilk sayfanın veri adresi
        String pageParam;  // sayfa parametresi (yoksa null)
        String template;   // bölüm adresi şablonu, ör. https://site/reader/seri/{slug}; null: öğede adres var
        String idKey;      // şablondaki alan
        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("api", api);
                o.put("pageParam", pageParam == null ? JSONObject.NULL : pageParam);
                o.put("template", template == null ? JSONObject.NULL : template);
                o.put("idKey", idKey == null ? JSONObject.NULL : idKey);
            } catch (Exception ignored) { }
            return o;
        }
        static Recipe fromJson(JSONObject o) {
            if (o == null || o.optString("api", "").isEmpty()) return null;
            Recipe r = new Recipe();
            r.api = o.optString("api");
            r.pageParam = o.isNull("pageParam") ? null : o.optString("pageParam", null);
            r.template = o.isNull("template") ? null : o.optString("template", null);
            r.idKey = o.isNull("idKey") ? null : o.optString("idKey", null);
            return r;
        }
    }

    static final class Found {
        List<Parser.Chapter> chapters = new ArrayList<>();
        /** Henüz okunmamış veri sayfaları (sırayla okunmalı). */
        List<String> morePages = new ArrayList<>();
        /** Veride kilitli görünen bölümler (sayfada bağlantısı olsa da alınmaz). */
        Set<Double> locked = new LinkedHashSet<>();
        /** "Sonraki sayfa" bağlantısı veren siteler için. */
        String next;
        Recipe recipe;
    }

    static final String[] NUM_KEYS = {"number", "chapter", "chapterNumber", "chapter_number", "chapterNo", "chapter_no",
        "chapNum", "chap", "num", "no", "episode", "episodeNumber", "episode_number", "ep", "order", "sort"};
    static final String[] URL_KEYS = {"url", "link", "href", "permalink", "readUrl", "read_url", "path", "uri"};
    static final String[] ID_KEYS = {"slug", "chapterSlug", "chapter_slug", "chapterId", "chapter_id", "hid", "uuid", "_id", "id", "code", "key"};
    static final String[] LOCK_KEYS = {"isChapterLocked", "isLocked", "locked", "is_locked", "isPremium", "premium",
        "is_premium", "requiresPurchase", "requires_purchase", "isPaid", "is_paid", "vip"};
    static final String[] TOTAL_KEYS = {"totalPages", "total_pages", "last_page", "lastPage", "pageCount", "page_count", "pages", "totalPage", "total_page"};
    static final String[] PAGE_KEYS = {"page", "currentPage", "current_page", "pageNumber", "page_number"};
    static final String[] PAGE_PARAMS = {"page", "p", "pageNumber", "page_number", "pg"};
    static final String[] NEXT_KEYS = {"next", "next_page_url", "nextPage", "next_page", "nextUrl"};
    private static final Pattern NUM_IN_TITLE = Pattern.compile("(?:bölüm|bolum|chapter|ch\\.?|episode|ep\\.?)\\s*(\\d+(?:[.,]\\d+)?)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final int MAX_PAGES = 100;

    /* ------------------------------------------------------------------ */

    /**
     * @param pageUrl  seri sayfasının adresi
     * @param caps     yakalanan veri yanıtları
     * @param links    sayfadaki bağlantılar (adres şablonu bulmak için); null olabilir
     * @param known    önceden öğrenilmiş tarif (şablon için); null olabilir
     */
    static Found mine(String pageUrl, List<Capture> caps, List<String> links, Recipe known) {
        URL base;
        try { base = new URL(pageUrl); } catch (Exception e) { return new Found(); }

        // 1) Her yanıttaki bölüm benzeri dizileri topla
        List<Candidate> all = new ArrayList<>();
        for (Capture c : caps) {
            Object root = parse(c.body);
            if (root == null) continue;
            List<Candidate> found = new ArrayList<>();
            walk(root, 0, found);
            for (Candidate k : found) { k.capture = c; k.root = root; all.add(k); }
        }
        all.sort((x, y) -> Integer.compare(y.score, x.score));
        List<String> tokens = seriesTokens(base);
        // 2) En güçlüden başlayarak bu seriye ait olduğu doğrulanan ilk listeyi kullan
        for (Candidate best : all) {
            Found f = build(base, pageUrl, best, all, links, known, tokens);
            if (f != null && !f.chapters.isEmpty()) return f;
        }
        return new Found();
    }

    private static Found build(URL base, String pageUrl, Candidate best, List<Candidate> all, List<String> links,
                               Recipe known, List<String> tokens) {
        Found f = new Found();
        String endpoint = stripQuery(best.capture.url);
        List<Candidate> same = new ArrayList<>();
        for (Candidate k : all) {
            if (stripQuery(k.capture.url).equals(endpoint) && k.numKey.equals(best.numKey)
                && java.util.Objects.equals(k.urlKey, best.urlKey) && !same.contains(k)) same.add(k);
        }
        if (!same.contains(best)) same.add(0, best);

        // Adres kuralı
        String urlKey = best.urlKey;
        String template = null, idKey = null;
        if (urlKey == null) {
            if (known != null && known.template != null && (known.idKey == null || best.idKeys.contains(known.idKey))) {
                template = known.template;
                idKey = known.idKey;
            } else {
                String[] t = learnTemplate(base, best, links);
                if (t != null) { template = t[0]; idKey = t[1]; }
            }
            if (template == null && best.idKeys.contains("slug") && containsToken(best.capture.url, tokens)) {
                // Bağlantı görülmediyse en yaygın biçimi varsay: seri adresi + /slug
                template = pageUrl.replaceAll("/+$", "") + "/{slug}";
                idKey = "slug";
            }
            if (template == null) return null;
        }

        // Bu liste gerçekten bu serinin mi? (yan menüdeki "son güncellenen seriler" gibi listeleri ele)
        boolean belongs = containsToken(best.capture.url, tokens) || (template != null && containsToken(template, tokens));
        if (!belongs && urlKey != null) {
            int hit = 0, n = 0;
            for (int i = 0; i < Math.min(best.array.length(), 30); i++) {
                JSONObject o = best.array.optJSONObject(i);
                if (o == null) continue;
                n++;
                if (containsToken(o.optString(urlKey, ""), tokens)) hit++;
            }
            belongs = n > 0 && hit >= n * 0.6;
        }
        if (!belongs) return null;

        Map<Double, Parser.Chapter> byNum = new LinkedHashMap<>();
        for (Candidate k : same) {
            for (int i = 0; i < k.array.length(); i++) {
                JSONObject o = k.array.optJSONObject(i);
                if (o == null) continue;
                Double num = number(o, k.numKey);
                if (num != null && locked(o)) { f.locked.add(num); continue; }
                if (num == null || byNum.containsKey(num)) continue;
                String href = null;
                if (urlKey != null) {
                    String v = o.optString(urlKey, "");
                    if (!v.isEmpty()) try { href = new URL(base, v).toString(); } catch (Exception ignored) { }
                } else {
                    String v = idKey == null ? null : idValue(o, idKey);
                    if (v != null || idKey == null) {
                        href = template.replace("{num}", fmt(num));
                        if (idKey != null) href = href.replace("{" + idKey + "}", v);
                    }
                }
                if (href == null) continue;
                String title = firstString(o, "title", "name", "chapterTitle", "chapter_title", "label");
                String label = title != null && !title.isEmpty() ? title : "Bölüm " + fmt(num);
                byNum.put(num, new Parser.Chapter(num, href, label.length() > 120 ? label.substring(0, 120) : label));
            }
        }
        f.chapters = new ArrayList<>(byNum.values());
        f.chapters.sort((a, b) -> Double.compare(b.num, a.num));

        // Sayfalama
        Set<Integer> loaded = new LinkedHashSet<>();
        String pageParam = null;
        for (String p : PAGE_PARAMS) if (queryParam(best.capture.url, p) != null) { pageParam = p; break; }
        for (Candidate k : same) {
            Integer cur = pageParam != null ? toInt(queryParam(k.capture.url, pageParam)) : null;
            if (cur == null) cur = rootInt(k.root, PAGE_KEYS);
            loaded.add(cur == null ? 1 : cur);
        }
        Integer total = rootInt(best.root, TOTAL_KEYS);
        if (total != null && total > 1) {
            if (pageParam == null) pageParam = "page";
            for (int p = 1; p <= Math.min(total, MAX_PAGES); p++) {
                if (!loaded.contains(p)) f.morePages.add(withParam(best.capture.url, pageParam, String.valueOf(p)));
            }
        } else {
            String next = rootString(best.root, NEXT_KEYS);
            if (next != null && (next.startsWith("http") || next.startsWith("/"))) {
                try { f.next = new URL(new URL(best.capture.url), next).toString(); } catch (Exception ignored) { }
            }
        }

        Recipe r = new Recipe();
        r.api = pageParam != null && total != null ? withParam(best.capture.url, pageParam, "1") : best.capture.url;
        r.pageParam = total != null ? pageParam : null;
        r.template = template;
        r.idKey = idKey;
        f.recipe = r;
        return f;
    }

    /** Seri adresindeki ayırt edici parçalar (seri adı, kimliği). */
    static List<String> seriesTokens(URL base) {
        List<String> out = new ArrayList<>();
        for (String seg : base.getPath().split("/")) {
            String s = seg.toLowerCase(Locale.ROOT);
            if (s.length() < 4 || s.matches("(series|seri|manga|manhwa|manhua|webtoon|title|comic|comics|novel|read|oku|detail|details|book)")) continue;
            out.add(s);
        }
        return out;
    }

    private static boolean containsToken(String s, List<String> tokens) {
        if (s == null) return false;
        String low = s.toLowerCase(Locale.ROOT);
        for (String t : tokens) if (low.contains(t)) return true;
        return false;
    }

    /** Kilitli bölümleri listeden çıkarır. */
    static List<Parser.Chapter> dropLocked(List<Parser.Chapter> list, Set<Double> locked) {
        if (locked == null || locked.isEmpty()) return list;
        List<Parser.Chapter> out = new ArrayList<>();
        for (Parser.Chapter c : list) if (!locked.contains(c.num)) out.add(c);
        return out;
    }

    /** Bölüm listelerini birleştirir; aynı numarada öncekinin adresini korur. */
    static List<Parser.Chapter> merge(List<Parser.Chapter> a, List<Parser.Chapter> b) {
        Map<Double, Parser.Chapter> m = new LinkedHashMap<>();
        for (Parser.Chapter c : a) m.put(c.num, c);
        for (Parser.Chapter c : b) if (!m.containsKey(c.num)) m.put(c.num, c);
        List<Parser.Chapter> out = new ArrayList<>(m.values());
        out.sort((x, y) -> Double.compare(y.num, x.num));
        return out;
    }

    /* ------------------------------------------------------------------ */

    private static final class Candidate {
        JSONArray array;
        String numKey;
        String urlKey;
        Set<String> idKeys = new LinkedHashSet<>();
        int score;
        Capture capture;
        Object root;
    }

    private static Object parse(String body) {
        if (body == null) return null;
        String t = body.trim();
        try {
            if (t.startsWith("{")) return new JSONObject(t);
            if (t.startsWith("[")) return new JSONArray(t);
        } catch (Exception ignored) { }
        return null;
    }

    private static void walk(Object node, int depth, List<Candidate> out) {
        if (depth > 7 || node == null) return;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            Candidate c = judge(a);
            if (c != null) out.add(c);
            for (int i = 0; i < Math.min(a.length(), 5); i++) walk(a.opt(i), depth + 1, out);
        } else if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Iterator<String> it = o.keys();
            while (it.hasNext()) walk(o.opt(it.next()), depth + 1, out);
        }
    }

    /** Bu dizi bölüm listesine benziyor mu? */
    private static Candidate judge(JSONArray a) {
        if (a.length() == 0) return null;
        Map<String, Integer> numHits = new HashMap<>();
        Map<String, Integer> urlHits = new HashMap<>();
        Map<String, Integer> idHits = new HashMap<>();
        int objects = 0;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            objects++;
            for (String k : NUM_KEYS) if (number(o, k) != null) numHits.merge(k, 1, Integer::sum);
            if (titleNumber(o) != null) numHits.merge("#title", 1, Integer::sum);
            for (String k : URL_KEYS) {
                String v = o.optString(k, "");
                if (v.startsWith("http") || v.startsWith("/")) urlHits.merge(k, 1, Integer::sum);
            }
            for (String k : ID_KEYS) if (idValue(o, k) != null) idHits.merge(k, 1, Integer::sum);
        }
        if (objects == 0 || objects < a.length() * 0.6) return null;
        String numKey = bestKey(numHits, NUM_KEYS, objects);
        if (numKey == null && numHits.getOrDefault("#title", 0) >= objects * 0.6) numKey = "#title";
        if (numKey == null) return null;
        Candidate c = new Candidate();
        c.array = a;
        c.numKey = numKey;
        c.urlKey = bestKey(urlHits, URL_KEYS, objects);
        for (String k : ID_KEYS) if (idHits.getOrDefault(k, 0) >= objects * 0.6) c.idKeys.add(k);
        if (c.urlKey == null && c.idKeys.isEmpty()) return null;
        // Bölüm numaraları birbirinden farklı olmalı (sayfa resmi dizileri gibi tek tip değerleri ele)
        Set<Double> nums = new LinkedHashSet<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null) { Double n = number(o, numKey); if (n != null) nums.add(n); }
        }
        if (nums.size() < Math.max(1, objects * 0.6)) return null;
        // Resim listesi (sayfalar) bölüm değildir
        int images = 0;
        for (int i = 0; i < Math.min(a.length(), 10); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && firstString(o, "imageUrl", "image_url", "src", "img") != null && number(o, "number") == null) images++;
        }
        if (images > 0 && c.urlKey == null && !c.idKeys.contains("slug")) return null;
        c.score = nums.size() * 10 + (c.urlKey != null ? 3 : 0) + (c.idKeys.contains("slug") ? 2 : 0) + (numKey.contains("hapter") || numKey.equals("number") ? 2 : 0);
        return c;
    }

    private static String bestKey(Map<String, Integer> hits, String[] order, int objects) {
        for (String k : order) if (hits.getOrDefault(k, 0) >= objects * 0.6) return k;
        return null;
    }

    static Double number(JSONObject o, String key) {
        if ("#title".equals(key)) return titleNumber(o);
        if (!o.has(key) || o.isNull(key)) return null;
        Object v = o.opt(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || d < 0 || d > 100000 ? null : d;
        }
        if (v instanceof String) {
            String s = ((String) v).trim().replace(',', '.');
            if (s.matches("\\d{1,6}(\\.\\d+)?")) return Double.parseDouble(s);
        }
        return null;
    }

    private static Double titleNumber(JSONObject o) {
        String t = firstString(o, "title", "name", "label", "chapterTitle", "chapter_title");
        if (t == null) return null;
        Matcher m = NUM_IN_TITLE.matcher(t);
        return m.find() ? Double.parseDouble(m.group(1).replace(',', '.')) : null;
    }

    private static boolean locked(JSONObject o) {
        for (String k : LOCK_KEYS) if (o.optBoolean(k, false)) return true;
        return false;
    }

    private static String idValue(JSONObject o, String key) {
        if (key == null || !o.has(key) || o.isNull(key)) return null;
        Object v = o.opt(key);
        if (v instanceof String) {
            String s = ((String) v).trim();
            return s.isEmpty() || s.contains(" ") || s.length() > 200 ? null : s;
        }
        if (v instanceof Number) return String.valueOf(((Number) v).longValue());
        return null;
    }

    private static String firstString(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v instanceof String && !((String) v).trim().isEmpty()) return ((String) v).trim();
        }
        return null;
    }

    /**
     * Sayfadaki bağlantılarla öğeleri eşleştirip adres şablonu çıkarır.
     * Ör. öğe {slug:"bolum-41"} ve bağlantı /reader/seri/bolum-41 -> /reader/seri/{slug}
     */
    private static String[] learnTemplate(URL base, Candidate c, List<String> links) {
        if (links == null || links.isEmpty()) return null;
        Map<String, Integer> votes = new HashMap<>();
        Map<String, String> keyOf = new HashMap<>();
        int limit = Math.min(c.array.length(), 80);
        for (String key : c.idKeys) {
            Map<String, String[]> valueSet = new HashMap<>(); // küçük harf değer -> {değer, bölüm no}
            for (int i = 0; i < limit; i++) {
                JSONObject o = c.array.optJSONObject(i);
                String v = o == null ? null : idValue(o, key);
                Double n = o == null ? null : number(o, c.numKey);
                if (v != null && v.length() >= 2) valueSet.put(v.toLowerCase(Locale.ROOT), new String[]{v, n == null ? null : fmt(n)});
            }
            if (valueSet.isEmpty()) continue;
            for (String href : links) {
                URL u;
                try { u = new URL(base, href); } catch (Exception e) { continue; }
                if (!u.getHost().equalsIgnoreCase(base.getHost())) continue;
                String[] seg = u.getPath().split("/");
                for (int i = 0; i < seg.length; i++) {
                    String low = seg[i].toLowerCase(Locale.ROOT);
                    if (low.isEmpty()) continue;
                    String repl = null;
                    String[] hit = valueSet.get(low);
                    if (hit != null) repl = "{" + key + "}";
                    else {
                        // "aB3x-chapter-5" gibi: değer + numara
                        for (Map.Entry<String, String[]> e : valueSet.entrySet()) {
                            String v = e.getKey();
                            if (v.length() < 3) continue;
                            int at = low.startsWith(v + "-") ? 0 : (low.endsWith("-" + v) ? low.length() - v.length() : -1);
                            if (at < 0) continue;
                            String rest = (at == 0 ? seg[i].substring(v.length()) : seg[i].substring(0, at));
                            String num = e.getValue()[1];
                            if (num != null && rest.matches(".*\\b" + Pattern.quote(num) + "\\b.*")) {
                                rest = rest.replaceFirst("\\b" + Pattern.quote(num) + "\\b", "{num}");
                            } else if (rest.matches(".*\\d.*")) continue; // numara değişkense şablona çevrilemez
                            repl = at == 0 ? "{" + key + "}" + rest : rest + "{" + key + "}";
                            break;
                        }
                    }
                    if (repl == null) continue;
                    String[] copy = seg.clone();
                    copy[i] = repl;
                    String t = u.getProtocol() + "://" + u.getAuthority() + String.join("/", copy) + (u.getPath().endsWith("/") ? "/" : "");
                    votes.merge(t, 1, Integer::sum);
                    keyOf.put(t, key);
                }
            }
        }
        String best = null;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            if (best == null || e.getValue() > votes.get(best)
                || (e.getValue().equals(votes.get(best)) && keyRank(keyOf.get(e.getKey())) < keyRank(keyOf.get(best)))) best = e.getKey();
        }
        return best == null ? null : new String[]{best, keyOf.get(best)};
    }

    private static int keyRank(String k) {
        for (int i = 0; i < ID_KEYS.length; i++) if (ID_KEYS[i].equals(k)) return i;
        return 99;
    }

    private static Integer rootInt(Object root, String[] keys) {
        if (!(root instanceof JSONObject)) return null;
        JSONObject o = (JSONObject) root;
        Integer v = intOf(o, keys);
        if (v != null) return v;
        for (String box : new String[]{"meta", "pagination", "paging", "pageInfo", "page_info", "data"}) {
            JSONObject b = o.optJSONObject(box);
            if (b != null) { v = intOf(b, keys); if (v != null) return v; }
        }
        return null;
    }

    private static Integer intOf(JSONObject o, String[] keys) {
        for (String k : keys) {
            Object v = o.opt(k);
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof String && ((String) v).matches("\\d{1,4}")) return Integer.parseInt((String) v);
        }
        return null;
    }

    private static String rootString(Object root, String[] keys) {
        if (!(root instanceof JSONObject)) return null;
        JSONObject o = (JSONObject) root;
        for (JSONObject b : new JSONObject[]{o, o.optJSONObject("links"), o.optJSONObject("meta"), o.optJSONObject("pagination")}) {
            if (b == null) continue;
            for (String k : keys) {
                Object v = b.opt(k);
                if (v instanceof String && !((String) v).isEmpty()) return (String) v;
            }
        }
        return null;
    }

    static String stripQuery(String u) {
        int q = u.indexOf('?');
        return q < 0 ? u : u.substring(0, q);
    }

    static String queryParam(String url, String name) {
        int q = url.indexOf('?');
        if (q < 0) return null;
        for (String kv : url.substring(q + 1).split("&")) {
            int e = kv.indexOf('=');
            String k = e < 0 ? kv : kv.substring(0, e);
            if (k.equals(name)) return e < 0 ? "" : kv.substring(e + 1);
        }
        return null;
    }

    static String withParam(String url, String name, String value) {
        int hash = url.indexOf('#');
        if (hash >= 0) url = url.substring(0, hash);
        int q = url.indexOf('?');
        if (q < 0) return url + "?" + name + "=" + value;
        StringBuilder sb = new StringBuilder(url.substring(0, q + 1));
        boolean replaced = false, first = true;
        for (String kv : url.substring(q + 1).split("&")) {
            if (kv.isEmpty()) continue;
            int e = kv.indexOf('=');
            String k = e < 0 ? kv : kv.substring(0, e);
            if (!first) sb.append('&');
            first = false;
            if (k.equals(name)) { sb.append(name).append('=').append(value); replaced = true; }
            else sb.append(kv);
        }
        if (!replaced) sb.append(first ? "" : "&").append(name).append('=').append(value);
        return sb.toString();
    }

    private static Integer toInt(String s) {
        try { return s == null ? null : Integer.parseInt(s); } catch (Exception e) { return null; }
    }

    private static String fmt(double n) {
        return n == Math.rint(n) ? String.valueOf((long) n) : String.valueOf(n);
    }
}
