package com.yildiz.mangatakip;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Base64;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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

/**
 * Türkçe çeviri motoru: resimdeki yazıları okur (ML Kit), çevirir (Gemini → Google Çeviri → çevrimdışı)
 * ve her baloncuğun rengini/iç alanını ölçer. Manga Çevirici uygulamasındaki motorun aynısı.
 */
final class Ceviri {
    private Ceviri() { }

    private static final String UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";

    private static TextRecognizer recognizer;
    private static Translator offline;
    private static volatile Boolean offlineOk;

    private static synchronized TextRecognizer recognizer() { return recognizer("latin"); }

    private static final Map<String, TextRecognizer> RECS = new HashMap<>();

    /** Yazı okuyucu: "latin", "ja" (Japonca), "ko" (Korece), "zh" (Çince). */
    private static synchronized TextRecognizer recognizer(String script) {
        TextRecognizer r = RECS.get(script);
        if (r != null) return r;
        switch (script) {
            case "ja": r = TextRecognition.getClient(new com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions.Builder().build()); break;
            case "ko": r = TextRecognition.getClient(new com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions.Builder().build()); break;
            case "zh": r = TextRecognition.getClient(new com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build()); break;
            default: r = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS); break;
        }
        RECS.put(script, r);
        return r;
    }

    /** Sayfadaki yazı Japonca, Korece, Çince mi yoksa Latin harfli mi? */
    static String detectScript(Bitmap bmp) {
        try {
            InputImage in = InputImage.fromBitmap(bmp, 0);
            String ja = Tasks.await(recognizer("ja").process(in), 30, TimeUnit.SECONDS).getText();
            String ko = Tasks.await(recognizer("ko").process(in), 30, TimeUnit.SECONDS).getText();
            int kana = 0, han = 0, hangul = 0;
            for (int i = 0; i < ja.length(); i++) {
                Character.UnicodeScript s = Character.UnicodeScript.of(ja.charAt(i));
                if (s == Character.UnicodeScript.HIRAGANA || s == Character.UnicodeScript.KATAKANA) kana++;
                else if (s == Character.UnicodeScript.HAN) han++;
            }
            for (int i = 0; i < ko.length(); i++) {
                if (Character.UnicodeScript.of(ko.charAt(i)) == Character.UnicodeScript.HANGUL) hangul++;
            }
            if (hangul >= 6 && hangul > kana + han / 2) return "ko";
            if (kana >= 4) return "ja";
            if (han >= 8) return "zh";
        } catch (Exception ignored) { }
        return "latin";
    }

    private static synchronized Translator offline() {
        if (offline == null) {
            TranslatorOptions o = new TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.TURKISH)
                .build();
            offline = Translation.getClient(o);
        }
        return offline;
    }

    /** Çevrimdışı Türkçe paket telefonda var mı? (arka planda çağır) */
    static boolean offlineReady() {
        Boolean k = offlineOk;
        if (k != null && k) return true;
        try {
            boolean r = Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(
                new TranslateRemoteModel.Builder(TranslateLanguage.TURKISH).build()), 10, TimeUnit.SECONDS);
            offlineOk = r;
            return r;
        } catch (Exception e) { return false; }
    }

    /** Arka planda, sadece Wi-Fi'deyken paketi indirir (son çare yedek olsun diye). */
    static void downloadOfflineQuietly() {
        try {
            if (offlineReady()) return;
            Tasks.await(offline().downloadModelIfNeeded(new DownloadConditions.Builder().requireWifi().build()), 15, TimeUnit.MINUTES);
            offlineOk = true;
        } catch (Exception ignored) { }
    }

    /** Çevrimdışı paketi indirir (arka planda çağır). */
    static void downloadOffline() throws Exception {
        Tasks.await(offline().downloadModelIfNeeded(new DownloadConditions.Builder().build()), 10, TimeUnit.MINUTES);
        offlineOk = true;
    }

    // ------------------------------------------------------------------ hafıza (aynı baloncuk ikinci kez çevrilmez)

    private static final String SKIP = "\u0001";
    private static final String MERGE = "\u0002";

    private static <K, V> Map<K, V> lru(int max) {
        return new LinkedHashMap<K, V>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<K, V> e) { return size() > max; }
        };
    }

    private static final Map<String, String> GEM_CACHE = lru(1500);
    private static final Map<String, String> OFF_CACHE = lru(1500);

    static String key(String src) {
        return src.toUpperCase(Locale.ENGLISH).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static String cacheGet(Map<String, String> m, String k) { synchronized (m) { return m.get(k); } }

    /** Birebir yoksa benzerini arar (ekrandaki okuma ile önceden yapılan okuma birkaç harf farklı olabilir). */
    private static String lookup(Map<String, String> m, String k) {
        String v = cacheGet(m, k);
        if (v != null || k.length() < 8) return v;
        Set<Integer> a = bigrams(k);
        String best = null;
        float bestS = 0;
        synchronized (m) {
            for (Map.Entry<String, String> e : m.entrySet()) {
                String ck = e.getKey();
                int mx = Math.max(ck.length(), k.length());
                if (Math.abs(ck.length() - k.length()) > mx * 0.25f) continue;
                float sc = dice(a, bigrams(ck));
                if (sc > bestS) { bestS = sc; best = e.getValue(); }
            }
        }
        return bestS >= 0.85f ? best : null;
    }

    private static Set<Integer> bigrams(String s) {
        Set<Integer> out = new HashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) out.add((s.charAt(i) << 16) | s.charAt(i + 1));
        return out;
    }

    private static float dice(Set<Integer> a, Set<Integer> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int n = 0;
        for (Integer x : a) if (b.contains(x)) n++;
        return 2f * n / (a.size() + b.size());
    }
    private static void cachePut(Map<String, String> m, String k, String v) { synchronized (m) { m.put(k, v); } }

    // ------------------------------------------------------------------ Gemini dinlenme süresi

    private static volatile long gemDownUntil = 0;

    static boolean geminiDown() { return SystemClock.uptimeMillis() < gemDownUntil; }

    /** Gemini hata verdi: bir süre hiç denenmez, Google Çeviri kullanılır. İlk seferde uyarı metni döner. */
    private static String markDown(Exception e) {
        String m = String.valueOf(e.getMessage());
        long d;
        if (m.contains("anahtar") || m.contains("bulunamadı")) d = 10 * 60000L;   // ayar hatası
        else if (m.contains("kota")) d = 60000L;                                  // dakikalık sınır
        else d = 20000L;                                                          // yoğunluk / bağlantı
        boolean fresh = !geminiDown();
        gemDownUntil = SystemClock.uptimeMillis() + d;
        return fresh ? "Gemini: " + m + " → Google Çeviri ile devam ediliyor" : null;
    }

    // ------------------------------------------------------------------ Google Çeviri (ücretsiz, anahtarsız)

    private static final Map<String, String> FREE_CACHE = lru(1500);
    private static volatile long googleDownUntil = 0;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);

    /** Google Çeviri ile çevirir; olmazsa çevrimdışı pakete geçer. */
    private static void translateFree(List<Block> list) throws Exception {
        List<Future<String>> fs = new ArrayList<>();
        for (Block b : list) {
            String hit = cacheGet(FREE_CACHE, key(b.src));
            if (hit != null) { b.tr = hit; fs.add(null); continue; }
            final String src = b.src;
            fs.add(POOL.submit(() -> google(src)));
        }
        List<Block> failed = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Future<String> f = fs.get(i);
            if (f == null) continue;
            Block b = list.get(i);
            try {
                String r = f.get(15, TimeUnit.SECONDS);
                b.tr = r == null ? "" : r.trim();
                if (!b.tr.isEmpty()) cachePut(FREE_CACHE, key(b.src), b.tr);
                else failed.add(b);
            } catch (Exception e) {
                failed.add(b);
            }
        }
        if (!failed.isEmpty()) {
            Kayit.add("Google Çeviri " + failed.size() + "/" + list.size() + " yazıyı çeviremedi" + (offlineReady() ? " → çevrimdışı paket" : " (çevrimdışı paket yok)"));
            if (offlineReady()) translateOffline(failed, OFF_CACHE);
            else if (failed.size() == list.size()) throw new Exception("Çeviri yapılamadı: internet yok ve çevrimdışı paket inmemiş.");
        }
    }

    private static String google(String text) throws Exception {
        if (SystemClock.uptimeMillis() < googleDownUntil) throw new Exception("Google Çeviri dinleniyor");
        String q = URLEncoder.encode(sentenceCase(text), "UTF-8");
        URL u = new URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=tr&dt=t&q=" + q);
        HttpURLConnection h = (HttpURLConnection) u.openConnection();
        try {
            h.setConnectTimeout(8000);
            h.setReadTimeout(10000);
            h.setRequestProperty("User-Agent", UA);
            int code = h.getResponseCode();
            if (code != 200) {
                if (code == 429 || code >= 500) googleDownUntil = SystemClock.uptimeMillis() + 60000;
                Kayit.add("Google Çeviri hata " + code);
                throw new Exception("Google Çeviri hatası " + code);
            }
            JSONArray a = new JSONArray(readAll(h.getInputStream()));
            JSONArray segs = a.getJSONArray(0);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segs.length(); i++) {
                JSONArray seg = segs.optJSONArray(i);
                if (seg != null && !seg.isNull(0)) sb.append(seg.optString(0, ""));
            }
            return sb.toString();
        } finally {
            h.disconnect();
        }
    }

    private static void union(Block t, Block f) {
        t.box.union(f.box);
        t.lines.addAll(f.lines);
        t.upper = t.upper || f.upper;
        t.area = null; // yeniden ölçülecek
    }

    // ------------------------------------------------------------------ yazı okuma

    private static List<Block> ocr(Bitmap shot, int topSkip, Rect exclude) throws Exception {
        return ocr(shot, topSkip, exclude, "latin");
    }

    private static List<Block> ocr(Bitmap shot, int topSkip, Rect exclude, String script) throws Exception {
        Text t = Tasks.await(recognizer(script).process(InputImage.fromBitmap(shot, 0)), 30, TimeUnit.SECONDS);
        List<Block> list = new ArrayList<>();
        for (Text.TextBlock tb : t.getTextBlocks()) {
            Rect bb = tb.getBoundingBox();
            if (bb == null) continue;
            String s = clean(tb.getText());
            if (junk(s)) continue;
            if (bb.exactCenterY() < topSkip) continue;                 // durum çubuğu
            if (exclude != null && Rect.intersects(exclude, bb)) continue; // kendi düğmemiz
            Block b = new Block(new RectF(bb), s);
            float sum = 0; int n = 0;
            for (Text.Line ln : tb.getLines()) {
                Rect lb = ln.getBoundingBox();
                if (lb == null) continue;
                b.lines.add(new RectF(lb));
                sum += lb.width() >= lb.height() * 0.8f ? lb.height() : lb.width(); n++; // dikey yazıda genişlik
            }
            if (b.lines.isEmpty()) b.lines.add(new RectF(bb));
            b.lineH = n > 0 ? sum / n : bb.height();
            list.add(b);
        }
        merge(list);
        // Türkçe yazılar çevrilmez, olduğu gibi kalır
        int trN = 0, allN = list.size();
        for (java.util.Iterator<Block> it = list.iterator(); it.hasNext(); ) {
            if (turkish(it.next().src)) { it.remove(); trN++; }
        }
        int[] st = STATS.get();
        st[0] = trN;
        st[1] = allN;
        for (Block b : list) b.upper = mostlyUpper(b.src);
        return list;
    }

    static String clean(String s) {
        return s.replace("-\n", "").replace('\n', ' ').replaceAll("\\s+", " ").trim();
    }

    private static boolean junk(String s) {
        int letters = 0;
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) letters++;
        if (letters < 2) return true;
        String l = s.toLowerCase(Locale.ROOT);
        return l.contains("http") || l.contains("www.") || l.matches(".*\\.(com|net|org|io|co|to|me)(/.*)?");
    }

    /** Aynı baloncuğa ait olup ayrı okunan parçaları birleştirir. */
    private static void merge(List<Block> list) {
        boolean changed = true;
        while (changed) {
            changed = false;
            outer:
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    Block a = list.get(i), b = list.get(j);
                    if (!close(a, b)) continue;
                    Block first = a.box.top <= b.box.top ? a : b;
                    Block second = first == a ? b : a;
                    first.src = first.src + " " + second.src;
                    first.box.union(second.box);
                    first.lines.addAll(second.lines);
                    first.lineH = (first.lineH + second.lineH) / 2f;
                    list.remove(second);
                    changed = true;
                    break outer;
                }
            }
        }
    }

    private static boolean close(Block a, Block b) {
        float lh = (a.lineH + b.lineH) / 2f;
        float gap = Math.max(a.box.top, b.box.top) - Math.min(a.box.bottom, b.box.bottom);
        float overlap = Math.min(a.box.right, b.box.right) - Math.max(a.box.left, b.box.left);
        float minW = Math.min(a.box.width(), b.box.width());
        return gap < lh * 0.8f && overlap > minW * 0.3f;
    }

    private static boolean mostlyUpper(String s) {
        int up = 0, lo = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isUpperCase(ch)) up++;
            else if (Character.isLowerCase(ch)) lo++;
        }
        return up >= 3 && up > lo * 2;
    }

    /** "THAT KID! DIDN'T HE" → "That kid! Didn't he" (çeviri motoru büyük harfte kötü çalışır). */
    static String sentenceCase(String s) {
        if (!mostlyUpper(s)) return s;
        StringBuilder b = new StringBuilder(s.toLowerCase(Locale.ENGLISH));
        boolean cap = true;
        for (int i = 0; i < b.length(); i++) {
            char ch = b.charAt(i);
            if (cap && Character.isLetter(ch)) { b.setCharAt(i, Character.toUpperCase(ch)); cap = false; }
            else if (ch == '.' || ch == '!' || ch == '?') cap = true;
        }
        return b.toString().replaceAll("\\bi\\b", "I");
    }

    // ------------------------------------------------------------------ çevrimdışı

    private static void translateOffline(List<Block> list, Map<String, String> cache) throws Exception {
        Translator t = offline();
        for (Block b : list) {
            String k = key(b.src);
            String hit = cacheGet(cache, k);
            if (hit != null && !hit.startsWith(SKIP) && !hit.startsWith(MERGE)) { b.tr = hit; continue; }
            String r = Tasks.await(t.translate(sentenceCase(b.src)), 30, TimeUnit.SECONDS);
            b.tr = r == null ? "" : r.trim();
            if (!b.tr.isEmpty()) cachePut(cache, k, b.tr);
        }
    }


    // ------------------------------------------------------------------ Gemini (bir istekte birkaç sayfa)

    private static final Set<String> NO_THINK = new HashSet<>();

    /** Seçili model meşgulse / yoksa / kotası dolduysa sırayla denenecek yedek modeller. */
    private static final String[] FALLBACK_MODELS = {
        "gemini-3.5-flash", "gemini-3.6-flash", "gemini-2.5-flash",
        "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-flash-lite-latest", "gemini-2.5-flash-lite"
    };
    /** Bu oturumda en son çalışan model (önce o denenir). */
    static volatile String goodModel;

    /**
     * Gemini'yi çağırır; model "yoğun" derse bir kez daha dener, yine olmazsa ya da model yoksa / kotası
     * dolduysa sıradaki modele geçer. Anahtar hatası ve bağlantı sorunu hemen bildirilir.
     */
    private static String callFast(String key, String model, JSONObject body, double temp, int timeout) throws Exception {
        List<String> order = new ArrayList<>();
        if (goodModel != null) order.add(goodModel);
        if (!order.contains(model)) order.add(model);
        for (String m : FALLBACK_MODELS) if (!order.contains(m)) order.add(m);
        Exception last = null;
        for (String m : order) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    String r = callFastOne(key, m, body, temp, timeout);
                    if (!m.equals(goodModel)) {
                        goodModel = m;
                        if (!m.equals(model)) Kayit.add("Gemini: " + model + " kullanılamadı, " + m + " ile devam");
                    }
                    return r;
                } catch (java.io.IOException e) {
                    throw e; // bağlantı yok / zaman aşımı: başka model de aynı olur
                } catch (Exception e) {
                    last = e;
                    String msg = String.valueOf(e.getMessage());
                    if (msg.contains("anahtar")) throw e;              // anahtar hatalı: model değiştirmek işe yaramaz
                    if (msg.contains("yoğun") && attempt == 0) { Thread.sleep(2000); continue; }
                    if (m.equals(goodModel)) goodModel = null;
                    break;                                              // yok / kota / yoğun: sıradaki model
                }
            }
        }
        throw last != null ? last : new Exception("yanıt vermedi");
    }

    private static String callFastOne(String key, String model, JSONObject body, double temp, int timeout) throws Exception {
        JSONObject gc = new JSONObject().put("responseMimeType", "application/json").put("temperature", temp);
        boolean think;
        synchronized (NO_THINK) { think = !NO_THINK.contains(model); }
        if (think) {
            JSONObject tc = model.contains("2.5")
                ? new JSONObject().put("thinkingBudget", model.contains("pro") ? 128 : 0)
                : new JSONObject().put("thinkingLevel", "minimal");
            gc.put("thinkingConfig", tc);
            body.put("generationConfig", gc);
            try {
                return callGemini(key, model, body, timeout);
            } catch (BadRequest e) {
                synchronized (NO_THINK) { NO_THINK.add(model); }
                gc.remove("thinkingConfig");
            }
        }
        body.put("generationConfig", gc);
        return callGemini(key, model, body, timeout);
    }

    /** Ayarlardaki "Dene" düğmesi: anahtar ve model çalışıyor mu? */
    static String testKey(String key, String model) throws Exception {
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                .put("parts", new JSONArray().put(new JSONObject().put("text",
                    "Translate to Turkish. Answer as JSON {\"tr\":\"...\"}: What did you say?!")))));
        long t0 = System.currentTimeMillis();
        String r = callFast(key, model, body, 0.2, 30000).trim();
        String tr = r;
        try { tr = new JSONObject(r.substring(r.indexOf('{'), r.lastIndexOf('}') + 1)).optString("tr", r); } catch (Exception ignored) { }
        return tr + "  (" + goodModel + ", " + (System.currentTimeMillis() - t0) / 100 / 10.0 + " sn)";
    }

    private static final class BadRequest extends Exception {
        BadRequest(String m) { super(m); }
    }

    private static String callGemini(String key, String model, JSONObject body, int readTimeout) throws Exception {
        URL u = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent");
        HttpURLConnection h = (HttpURLConnection) u.openConnection();
        try {
            h.setRequestMethod("POST");
            h.setDoOutput(true);
            h.setConnectTimeout(15000);
            h.setReadTimeout(readTimeout);
            h.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            h.setRequestProperty("x-goog-api-key", key);
            try (OutputStream os = h.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = h.getResponseCode();
            InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
            String resp = in == null ? "" : readAll(in);
            if (code == 400 && resp.toLowerCase(Locale.ROOT).contains("think")) throw new BadRequest(resp);
            if (code != 200) throw new Exception(errorText(code, resp, model));
            JSONObject r = new JSONObject(resp);
            JSONArray cands = r.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) {
                JSONObject fb = r.optJSONObject("promptFeedback");
                String why = fb != null ? fb.optString("blockReason", "") : "";
                throw new Exception("yanıt vermedi" + (why.isEmpty() ? "" : " (" + why + ")"));
            }
            JSONObject content = cands.getJSONObject(0).optJSONObject("content");
            JSONArray ps = content == null ? null : content.optJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            if (ps != null) {
                for (int i = 0; i < ps.length(); i++) {
                    JSONObject p = ps.getJSONObject(i);
                    if (p.optBoolean("thought", false)) continue;
                    sb.append(p.optString("text", ""));
                }
            }
            if (sb.length() == 0) throw new Exception("boş yanıt verdi");
            return sb.toString();
        } finally {
            h.disconnect();
        }
    }

    private static String errorText(int code, String resp, String model) {
        String msg = "";
        try { msg = new JSONObject(resp).getJSONObject("error").optString("message", ""); } catch (Exception ignored) { }
        if (code == 400 && msg.toLowerCase(Locale.ROOT).contains("api key")) return "API anahtarı geçersiz";
        if (code == 401 || code == 403) return "API anahtarı geçersiz ya da yetkisiz";
        if (code == 404) return "\"" + model + "\" modeli bulunamadı, model adını kontrol et";
        if (code == 429) return "kota doldu, biraz bekleyip tekrar dene";
        if (code >= 500) return "şu an yoğun, tekrar dene";
        return "hata " + code + (msg.isEmpty() ? "" : ": " + (msg.length() > 120 ? msg.substring(0, 120) : msg));
    }

    static String readAll(InputStream in) throws Exception {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = i.read(buf)) > 0) bo.write(buf, 0, r);
            return bo.toString("UTF-8");
        }
    }

    // ------------------------------------------------------------------ baloncuk analizi

    private static int dist(int a, int b) {
        return Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b)) + Math.abs(Color.blue(a) - Color.blue(b));
    }

    private static int lum(int c) {
        return (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    /**
     * 1) Baloncuğun zemin rengini birebir bulur (silinen yerde gri iz kalmasın).
     * 2) Yazı rengini bulur.
     * 3) Yazının etrafında, sadece zemin renginden oluşan en büyük dikdörtgeni büyütür:
     *    baloncuğun kenar çizgisini geçemez, böylece Türkçe yazı baloncuğun dışına taşmaz.
     */
    static void analyze(Bitmap shot, Block b) {
        int W = shot.getWidth(), H = shot.getHeight();
        RectF bx = b.box;
        float lh = b.lineH > 0 ? b.lineH : Math.max(12f, bx.height());
        b.lineH = lh;
        b.area = new RectF(bx);
        b.bubble = false;
        float m = Math.max(bx.width(), bx.height()) * 0.8f + lh * 2f;
        int wl = clamp((int) (bx.left - m), 0, W - 1);
        int wt = clamp((int) (bx.top - m), 0, H - 1);
        int wr = clamp((int) (bx.right + m), wl + 1, W);
        int wb = clamp((int) (bx.bottom + m), wt + 1, H);
        int ww = wr - wl, wh = wb - wt;
        if (ww < 6 || wh < 6) return;
        int[] px = new int[ww * wh];
        shot.getPixels(px, 0, ww, wl, wt, ww, wh);

        // silinecek satırlar (biraz genişletilmiş) — bu pikseller "boş" sayılır
        int pad = Math.max(2, Math.round(lh * 0.2f));
        byte[] text = new byte[ww * wh];
        for (RectF ln : b.lines) {
            int l = clamp((int) ln.left - wl - pad, 0, ww), t = clamp((int) ln.top - wt - pad, 0, wh);
            int r = clamp((int) Math.ceil(ln.right) - wl + pad, 0, ww), bt = clamp((int) Math.ceil(ln.bottom) - wt + pad, 0, wh);
            for (int y = t; y < bt; y++) for (int x = l; x < r; x++) text[y * ww + x] = 1;
        }
        int il = clamp((int) bx.left - wl - pad, 0, ww - 1), it = clamp((int) bx.top - wt - pad, 0, wh - 1);
        int ir = clamp((int) Math.ceil(bx.right) - wl + pad, il + 1, ww), ib = clamp((int) Math.ceil(bx.bottom) - wt + pad, it + 1, wh);

        // 1) zemin rengi: kutunun hemen çevresindeki birebir en sık renk
        int ring = Math.max(4, Math.round(lh * 0.6f));
        int rl = clamp(il - ring, 0, ww - 1), rt = clamp(it - ring, 0, wh - 1);
        int rr = clamp(ir + ring, rl + 1, ww), rb = clamp(ib + ring, rt + 1, wh);
        HashMap<Integer, int[]> exact = new HashMap<>();
        int total = 0;
        int[] cnt = new int[4096];
        long[] sr = new long[4096], sg = new long[4096], sbl = new long[4096];
        for (int y = rt; y < rb; y++) {
            for (int x = rl; x < rr; x++) {
                int i = y * ww + x;
                if (text[i] != 0) continue;
                int p = px[i] | 0xFF000000;
                total++;
                int[] e = exact.get(p);
                if (e == null) exact.put(p, new int[]{1}); else e[0]++;
                int q = ((Color.red(p) >> 4) << 8) | ((Color.green(p) >> 4) << 4) | (Color.blue(p) >> 4);
                cnt[q]++; sr[q] += Color.red(p); sg[q] += Color.green(p); sbl[q] += Color.blue(p);
            }
        }
        int bestC = 0, bestN = 0;
        for (Map.Entry<Integer, int[]> e : exact.entrySet()) if (e.getValue()[0] > bestN) { bestN = e.getValue()[0]; bestC = e.getKey(); }
        if (total > 0 && bestN >= total * 0.15f) {
            b.bg = bestC;
        } else {
            int best = 0;
            for (int q = 1; q < 4096; q++) if (cnt[q] > cnt[best]) best = q;
            if (cnt[best] > 0) b.bg = Color.rgb((int) (sr[best] / cnt[best]), (int) (sg[best] / cnt[best]), (int) (sbl[best] / cnt[best]));
        }

        // 2) yazı rengi: satırlarda zeminden en farklı pikseller
        int maxD = 0;
        for (int y = it; y < ib; y++) for (int x = il; x < ir; x++) if (text[y * ww + x] != 0) maxD = Math.max(maxD, dist(px[y * ww + x], b.bg));
        long fr = 0, fgc = 0, fb = 0; int fn = 0;
        for (int y = it; y < ib; y++) {
            for (int x = il; x < ir; x++) {
                int i = y * ww + x;
                if (text[i] == 0) continue;
                int p = px[i];
                if (dist(p, b.bg) >= maxD * 0.7f) { fr += Color.red(p); fgc += Color.green(p); fb += Color.blue(p); fn++; }
            }
        }
        if (fn > 0) b.fg = Color.rgb((int) (fr / fn), (int) (fgc / fn), (int) (fb / fn));
        if (dist(b.fg, b.bg) < 200) b.fg = lum(b.bg) > 140 ? 0xFF111111 : 0xFFFFFFFF;

        // 3) "dolu" pikseller için toplam tablosu (zemin rengi değil ve silinecek yazı değil)
        final int tol = 60;
        int sw = ww + 1;
        int[] integ = new int[sw * (wh + 1)];
        for (int y = 0; y < wh; y++) {
            int row = 0;
            for (int x = 0; x < ww; x++) {
                int i = y * ww + x;
                if (text[i] == 0 && dist(px[i], b.bg) > tol) row++;
                integ[(y + 1) * sw + x + 1] = integ[y * sw + x + 1] + row;
            }
        }

        int L = il, T = it, R = ir, B = ib;
        int step = Math.max(2, Math.round(lh / 5f));
        boolean gl = true, gt = true, gr = true, gb = true;
        int guard = 0;
        while ((gl || gt || gr || gb) && guard++ < 2000) {
            if (gl) { int n = L - step; if (n < 0 || bad(integ, sw, n, T, L, B) > (B - T) * step / 200) gl = false; else L = n; }
            if (gr) { int n = R + step; if (n > ww || bad(integ, sw, R, T, n, B) > (B - T) * step / 200) gr = false; else R = n; }
            if (gt) { int n = T - step; if (n < 0 || bad(integ, sw, L, n, R, T) > (R - L) * step / 200) gt = false; else T = n; }
            if (gb) { int n = B + step; if (n > wh || bad(integ, sw, L, B, R, n) > (R - L) * step / 200) gb = false; else B = n; }
        }
        RectF a = new RectF(wl + L, wt + T, wl + R, wt + B);
        a.inset(a.width() * 0.04f, a.height() * 0.04f);
        a.union(bx);
        b.area = a;
        b.bubble = a.width() > bx.width() * 1.15f || a.height() > bx.height() * 1.15f;
    }

    /** [l,r) x [t,b) içindeki dolu piksel sayısı. */
    private static int bad(int[] integ, int sw, int l, int t, int r, int b) {
        return integ[b * sw + r] - integ[t * sw + r] - integ[b * sw + l] + integ[t * sw + l];
    }

    // ------------------------------------------------------------------ bölüm çevirisi

    /** Bir resmin bir parçası. Bloklar önce parça, sonra tam resim koordinatındadır. */
    static final class Window {
        final Bitmap bmp;
        final int offY;
        List<Block> blocks = new ArrayList<>();
        int trCount, allCount; // bu parçada okunan Türkçe / toplam yazı
        Window(Bitmap bmp, int offY) { this.bmp = bmp; this.offY = offY; }
    }

    private static long lastGeminiCall = 0;

    /** Ücretsiz kota (dakikada ~10 istek) aşılmasın diye istekler arasında en az 6 sn. */
    private static void paceGemini() throws InterruptedException {
        synchronized (Ceviri.class) {
            long wait = lastGeminiCall + 6000 - SystemClock.uptimeMillis();
            if (wait > 0) Thread.sleep(wait);
            lastGeminiCall = SystemClock.uptimeMillis();
        }
    }

    /**
     * Parçaları okur, çevirir ve ölçer. Sonunda her parçanın blokları tam resim koordinatına kaydırılır;
     * sadece gösterilecek (çevirisi olan) bloklar kalır. Hangi motorun kullanıldığını döner.
     */
    static String translateWindows(Context c, List<Window> wins) throws Exception {
        for (Window w : wins) {
            w.blocks = ocr(w.bmp, 0, null);
            w.trCount = STATS.get()[0];
            w.allCount = STATS.get()[1];
            for (Block b : w.blocks) analyze(w.bmp, b);
        }
        String eng = TrPrefs.engine(c);
        boolean gem = "gemini".equals(eng) && !TrPrefs.key(c).isEmpty();
        boolean off = "offline".equals(eng);
        Map<String, String> cache = gem ? GEM_CACHE : (off ? OFF_CACHE : FREE_CACHE);

        // hafızadakiler
        List<List<Block>> asks = new ArrayList<>();
        List<Block> allAsk = new ArrayList<>();
        for (Window w : wins) {
            List<Block> ask = new ArrayList<>();
            Map<String, Block> byKey = new HashMap<>();
            for (Block b : w.blocks) byKey.put(key(b.src), b);
            List<Block> merges = new ArrayList<>();
            Map<Block, String> mergeTo = new HashMap<>();
            for (Block b : w.blocks) {
                String v = cacheGet(cache, key(b.src));
                if (v == null) ask.add(b);
                else if (v.equals(SKIP)) b.skip = true;
                else if (v.startsWith(MERGE)) { merges.add(b); mergeTo.put(b, v.substring(1)); }
                else b.tr = v;
            }
            for (Block b : merges) {
                Block t = byKey.get(mergeTo.get(b));
                if (t != null && !t.tr.isEmpty()) { b.mergeInto = t; union(t, b); }
                else ask.add(b);
            }
            asks.add(ask);
            allAsk.addAll(ask);
        }

        String used = gem ? "gemini" : off ? "offline" : "google";
        if (!allAsk.isEmpty()) {
            boolean done = false;
            if (gem && !geminiDown()) {
                paceGemini();
                long t0 = SystemClock.uptimeMillis();
                try {
                    geminiBatch(c, wins, asks);
                    record(allAsk);
                    done = true;
                    // Gemini'nin atladığı yazılar Google Çeviri'den
                    List<Block> miss = new ArrayList<>();
                    for (Block b : allAsk) if (!b.skip && b.mergeInto == null && b.tr.isEmpty()) miss.add(b);
                    if (!miss.isEmpty()) try { translateFree(miss); } catch (Exception ignored) { }
                    Kayit.add("Gemini: " + allAsk.size() + " yazı (" + (SystemClock.uptimeMillis() - t0) + " ms)");
                } catch (Exception e) {
                    markDown(e);
                    Kayit.add("Gemini hata: " + e.getMessage() + " → Google Çeviri");
                    for (Block b : allAsk) { b.tr = ""; b.skip = false; b.mergeInto = null; }
                }
            }
            if (!done) {
                if (off) {
                    if (!offlineReady()) throw new Exception("çevrimdışı paket inmemiş");
                    translateOffline(allAsk, OFF_CACHE);
                    used = "offline";
                } else {
                    translateFree(allAsk);
                    used = "google";
                }
            }
        }

        // birleşenleri yeniden ölç, gösterilecekleri seç, tam resim koordinatına kaydır
        for (Window w : wins) {
            List<Block> keep = new ArrayList<>();
            for (Block b : w.blocks) {
                if (b.skip || b.mergeInto != null || b.tr == null || b.tr.isEmpty()) continue;
                if (b.area == null) analyze(w.bmp, b);
                keep.add(b);
            }
            for (Block b : keep) {
                b.box.offset(0, w.offY);
                for (RectF r : b.lines) r.offset(0, w.offY);
                if (b.area != null) b.area.offset(0, w.offY);
            }
            w.blocks = keep;
        }
        return used;
    }

    /** Gemini kararlarını hafızaya yazar ve birleşenleri hedefe ekler. */
    private static void record(List<Block> asked) {
        for (Block b : asked) {
            String k = key(b.src);
            if (b.mergeInto != null) cachePut(GEM_CACHE, k, MERGE + key(b.mergeInto.src));
            else if (b.skip) cachePut(GEM_CACHE, k, SKIP);
            else if (!b.tr.isEmpty()) cachePut(GEM_CACHE, k, b.tr);
        }
        for (Block b : asked) if (b.mergeInto != null) union(b.mergeInto, b);
    }

    private static final String BATCH_PROMPT =
        "You are a professional manga/manhwa/manhua scanlation translator. The images are consecutive parts of ONE comic chapter, in reading order.\n"
      + "Translate the comic's text into natural, fluent, colloquial TURKISH that fits the characters' tone and emotion and the story context "
      + "(keep exclamations, keep character, place and technique names unchanged, be consistent across the parts). "
      + "The Turkish text must fit inside the same bubble, so keep it about as short as the original; prefer the shorter natural phrasing.\n"
      + "Below are OCR blocks per image: id, box as [ymin,xmin,ymax,xmax] on a 0-1000 scale of THAT image, and the OCR text "
      + "(it may contain errors, use the image to correct them).\n"
      + "For every OCR block output one item:\n"
      + "- If it is comic text (speech bubble, thought, narration box, sign, sound effect): give its Turkish translation in \"tr\".\n"
      + "- If it is NOT story text (website watermark, credits, \"read on ...\", ads, page numbers, URLs, scanlator notes): set \"skip\": true.\n"
      + "- If it is a continuation of another listed block inside the SAME bubble of the SAME image, set \"same_as\" to that block's id "
      + "and put the complete translation only on that block.\n"
      + "Answer ONLY with JSON: {\"items\":[{\"id\":0,\"tr\":\"...\",\"skip\":false,\"same_as\":-1}]}\n\n";

    /** Birkaç parçayı tek istekte çevirir (kota dostu). Kararları bloklara yazar. */
    private static void geminiBatch(Context c, List<Window> wins, List<List<Block>> asks) throws Exception {
        JSONArray parts = new JSONArray();
        StringBuilder list = new StringBuilder(BATCH_PROMPT);
        List<Block> ids = new ArrayList<>();
        List<Integer> idWin = new ArrayList<>();
        int img = 0;
        for (int k = 0; k < wins.size(); k++) {
            List<Block> ask = asks.get(k);
            if (ask.isEmpty()) continue;
            Window w = wins.get(k);
            int W = w.bmp.getWidth(), H = w.bmp.getHeight();
            int maxW = 720;
            Bitmap send = W > maxW ? Bitmap.createScaledBitmap(w.bmp, maxW, Math.max(1, Math.round(H * (maxW / (float) W))), true) : w.bmp;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            send.compress(Bitmap.CompressFormat.JPEG, 85, bo);
            if (send != w.bmp) send.recycle();
            parts.put(new JSONObject().put("inline_data", new JSONObject()
                .put("mime_type", "image/jpeg").put("data", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP))));
            list.append("Image ").append(img + 1).append(":\n");
            for (Block b : ask) {
                RectF r = b.box;
                list.append(ids.size()).append(" [")
                    .append(Math.round(r.top * 1000 / H)).append(',')
                    .append(Math.round(r.left * 1000 / W)).append(',')
                    .append(Math.round(r.bottom * 1000 / H)).append(',')
                    .append(Math.round(r.right * 1000 / W)).append("] ")
                    .append(JSONObject.quote(b.src)).append('\n');
                ids.add(b);
                idWin.add(k);
            }
            img++;
        }
        parts.put(new JSONObject().put("text", list.toString()));
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)));

        String txt;
        try {
            txt = callFast(TrPrefs.key(c), TrPrefs.model(c), body, 0.4, 90000);
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("geç cevap verdi");
        } catch (java.io.IOException e) {
            throw new Exception("bağlantı yok");
        }
        int s = txt.indexOf('{'), e = txt.lastIndexOf('}');
        if (s < 0 || e <= s) throw new Exception("anlaşılır yanıt gelmedi");
        JSONArray items = new JSONObject(txt.substring(s, e + 1)).optJSONArray("items");
        if (items == null) throw new Exception("anlaşılır yanıt gelmedi");
        int n = ids.size();
        for (int k = 0; k < items.length(); k++) {
            JSONObject it = items.optJSONObject(k);
            if (it == null) continue;
            int id = it.optInt("id", -1);
            if (id < 0 || id >= n) continue;
            Block b = ids.get(id);
            int same = it.optInt("same_as", -1);
            if (same >= 0 && same < n && same != id && idWin.get(same).equals(idWin.get(id))) { b.mergeInto = ids.get(same); continue; }
            if (it.optBoolean("skip", false)) { b.skip = true; continue; }
            b.tr = it.optString("tr", "").trim();
        }
        for (Block b : ids) {
            int guard = 0;
            while (b.mergeInto != null && b.mergeInto.mergeInto != null && guard++ < 10) b.mergeInto = b.mergeInto.mergeInto;
            if (b.mergeInto == b) b.mergeInto = null;
        }
    }

    // ------------------------------------------------------------------ Türkçe yazıya dokunma

    private static com.google.mlkit.nl.languageid.LanguageIdentifier langId;

    private static synchronized com.google.mlkit.nl.languageid.LanguageIdentifier langId() {
        if (langId == null) langId = com.google.mlkit.nl.languageid.LanguageIdentification.getClient();
        return langId;
    }

    /** Son okumada (bu iş parçacığında): [Türkçe yazı sayısı, toplam yazı sayısı] */
    static final ThreadLocal<int[]> STATS = ThreadLocal.withInitial(() -> new int[2]);

    /** Sadece okur (çevirmez): [Türkçe yazı, toplam yazı] */
    static int[] languageStats(Bitmap bmp) throws Exception {
        ocr(bmp, 0, null);
        int[] st = STATS.get();
        return new int[]{st[0], st[1]};
    }

    /** Yazı zaten Türkçe mi? (ğ, ş, ı gibi harfler + telefondaki dil tanıma) */
    static boolean turkish(String s) {
        int strong = 0, letters = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetter(ch)) letters++;
            if ("ğĞşŞıİ".indexOf(ch) >= 0) strong++;
        }
        if (strong >= 2) return true;
        if (letters < 6) return strong >= 1;
        try {
            String l = Tasks.await(langId().identifyLanguage(s.toLowerCase(Locale.ROOT)), 5, TimeUnit.SECONDS);
            if ("tr".equals(l)) return true;
            if ("und".equals(l)) return strong >= 1;
            return false;
        } catch (Exception e) {
            return strong >= 1;
        }
    }

    // ------------------------------------------------------------------ bölüm: önce oku, sonra tek istekte çevir

    /** Bir parçayı okur ve ölçer (çevirmez). Koordinatlar tam resim pikselidir. */
    static List<Block> readWindow(Bitmap bmp, int offY, String script) throws Exception {
        List<Block> bs = ocr(bmp, 0, null, script == null ? "latin" : script);
        for (Block b : bs) {
            analyze(bmp, b);
            b.box.offset(0, offY);
            for (RectF r : b.lines) r.offset(0, offY);
            if (b.area != null) b.area.offset(0, offY);
        }
        return bs;
    }

    /** Aynı baloncuğun parçasını hedefe ekler (alan yeniden ölçülmeden birleştirilir). */
    private static void mergeArea(Block t, Block f) {
        t.box.union(f.box);
        t.lines.addAll(f.lines);
        t.upper = t.upper || f.upper;
        if (t.area == null) t.area = new RectF(t.box);
        if (f.area != null) t.area.union(f.area);
        t.bubble = t.bubble || f.bubble;
        t.lineH = (t.lineH + f.lineH) / 2f;
    }

    private static final String TEXT_PROMPT =
        "You are the lead translator of a top Turkish manga/manhwa/manhua scanlation team.\n"
      + "The source language may be English, Japanese, Korean, Chinese or another language.\n"
      + "Below is ALL the text of ONE comic chapter in reading order, extracted by OCR. Each line is: id<TAB>text. "
      + "'=== PAGE n ===' marks page changes. OCR may contain recognition errors and may split one bubble into several lines: "
      + "use the story context to understand what is really meant.\n"
      + "Translate every line into natural, fluent, spoken TURKISH dialogue, the way a skilled Turkish fan translator would write it:\n"
      + "- Translate the MEANING, never word-for-word. Rewrite clumsy or literal phrasing into what a Turkish speaker would actually say.\n"
      + "- Keep each character's tone (anger, sarcasm, fear, humour) and the tense/logic of the original (e.g. 'I would have done it already' = 'çoktan yapardım').\n"
      + "- Read each bubble as a WHOLE sentence (join its OCR lines) and translate the complete thought, not line by line.\n"
      + "- Keep PERSONAL names as they are (e.g. Baili Jingwei, Shangguan Feiyun). But TRANSLATE meaningful names of places, sects, manors, "
      + "techniques, items and cultivation realms into natural Turkish, e.g. 'Flying Cloud Manor' = 'Uçan Bulut Malikanesi', "
      + "'Soaring Sword' = 'Yükselen Kılıç', 'Soul Harmony Stage' = 'Ruh Uyumu Aşaması'. Use the same Turkish name everywhere in the chapter.\n"
      + "- Keep it about as short as the original so it fits the bubble; drop filler words if needed.\n"
      + "- If a line is not story text (website watermark, credits, 'read first at ...', URLs, ads, scanlator notes, page numbers): set \"skip\": true.\n"
      + "- If a line is the continuation of the previous line(s) of the SAME bubble on the SAME page, set \"same_as\" to the id of the first line of that bubble "
      + "and put the complete translation of the whole bubble only on that first line.\n"
      + "- The page images are attached before each page's lines: LOOK at them. Read the bubbles yourself where the OCR is wrong "
      + "(misread letters like CLOUP→CLOUD, broken words like 'SET' + 'UP', missing words) and translate what the bubble really says.\n"
      + "- Typical English phrases must become natural Turkish, e.g. 'more than happy to' = 'seve seve', 'as for me' = 'bana gelince' only when it really means that, "
      + "'catch my breath' = 'soluklanmak'. Never output a sentence that would sound strange to a Turkish reader.\n"
      + "Answer ONLY with JSON, one item for EVERY id: {\"items\":[{\"id\":0,\"tr\":\"...\",\"skip\":false,\"same_as\":-1}]}\n\n";

    /**
     * Bölümün tüm yazılarını çevirir: Gemini'ye tek metin isteği (bütün bölümün bağlamıyla, kota dostu).
     * Gemini olmazsa Google Çeviri / çevrimdışı. Kullanılan motoru döner. Kararlar bloklara yazılır.
     */
    static String translateChapterTexts(Context c, List<List<Block>> pages) throws Exception {
        return translateChapterTexts(c, pages, null);
    }

    /** previews: her sayfanın küçük JPEG görüntüleri (Gemini okuma hatalarını resme bakıp düzeltsin); null olabilir. */
    static String translateChapterTexts(Context c, List<List<Block>> pages, List<List<byte[]>> previews) throws Exception {
        return translateChapterTexts(c, pages, previews, false);
    }

    /** aiOnly: kullanıcı "AI ile çevir" dedi — sadece Gemini; olmazsa Google'a düşmeden hata verir. */
    static String translateChapterTexts(Context c, List<List<Block>> pages, List<List<byte[]>> previews, boolean aiOnly) throws Exception {
        String eng = aiOnly ? "gemini" : TrPrefs.engine(c);
        if (aiOnly && TrPrefs.key(c).isEmpty()) throw new Exception("Gemini anahtarı girilmemiş");
        boolean gem = "gemini".equals(eng) && !TrPrefs.key(c).isEmpty();
        boolean off = "offline".equals(eng);
        Map<String, String> cache = gem ? GEM_CACHE : (off ? OFF_CACHE : FREE_CACHE);
        Map<Block, Integer> pageOf = new HashMap<>();
        List<Block> ask = new ArrayList<>();
        for (int pi = 0; pi < pages.size(); pi++) {
            List<Block> pg = pages.get(pi);
            Map<String, Block> byKey = new HashMap<>();
            for (Block b : pg) { pageOf.put(b, pi); byKey.put(key(b.src), b); }
            for (Block b : pg) {
                String v = cacheGet(cache, key(b.src));
                if (v == null) ask.add(b);
                else if (v.equals(SKIP)) b.skip = true;
                else if (v.startsWith(MERGE)) {
                    Block t = byKey.get(v.substring(1));
                    if (t != null && t != b) b.mergeInto = t; else ask.add(b);
                } else b.tr = v;
            }
        }
        String used = gem ? "gemini" : off ? "offline" : "google";
        if (!ask.isEmpty()) {
            boolean done = false;
            if (gem && (aiOnly || !geminiDown())) {
                long t0 = SystemClock.uptimeMillis();
                try {
                    for (int i = 0; i < ask.size(); i += 160) geminiText(c, ask.subList(i, Math.min(ask.size(), i + 160)), pageOf, previews);
                    TrPrefs.p(c).edit().remove("lastErr").putLong("lastOk", System.currentTimeMillis()).apply();
                    for (Block b : ask) {
                        String k = key(b.src);
                        if (b.mergeInto != null) cachePut(GEM_CACHE, k, MERGE + key(b.mergeInto.src));
                        else if (b.skip) cachePut(GEM_CACHE, k, SKIP);
                        else if (!b.tr.isEmpty()) cachePut(GEM_CACHE, k, b.tr);
                    }
                    List<Block> miss = new ArrayList<>();
                    for (Block b : ask) if (!b.skip && b.mergeInto == null && b.tr.isEmpty()) miss.add(b);
                    if (!miss.isEmpty()) try { translateFree(miss); } catch (Exception ignored) { }
                    done = true;
                    Kayit.add("Gemini: bölümün " + ask.size() + " yazısı tek istekte (" + (SystemClock.uptimeMillis() - t0) + " ms)");
                } catch (Exception e) {
                    if (aiOnly) {
                        Kayit.add("AI çevirisi olmadı: " + e.getMessage());
                        TrPrefs.p(c).edit().putString("lastErr", new java.text.SimpleDateFormat("dd.MM HH:mm", Locale.ROOT)
                            .format(new java.util.Date()) + " · " + e.getMessage()).apply();
                        throw e;
                    }
                    markDown(e);
                    Kayit.add("Gemini hata: " + e.getMessage() + " → Google Çeviri");
                    TrPrefs.p(c).edit().putString("lastErr", new java.text.SimpleDateFormat("dd.MM HH:mm", Locale.ROOT)
                        .format(new java.util.Date()) + " · " + e.getMessage()).apply();
                    for (Block b : ask) { b.tr = ""; b.skip = false; b.mergeInto = null; }
                }
            } else if (gem) {
                Kayit.add("Gemini dinleniyor → Google Çeviri");
            }
            if (!done) {
                if (off) {
                    if (!offlineReady()) throw new Exception("çevrimdışı paket inmemiş");
                    translateOffline(ask, OFF_CACHE);
                    used = "offline";
                } else {
                    translateFree(ask);
                    used = "google";
                }
            }
        }
        for (List<Block> pg : pages) for (Block b : pg) {
            int guard = 0;
            while (b.mergeInto != null && b.mergeInto.mergeInto != null && guard++ < 10) b.mergeInto = b.mergeInto.mergeInto;
            if (b.mergeInto == b) b.mergeInto = null;
            if (b.mergeInto != null) mergeArea(b.mergeInto, b);
        }
        return used;
    }

    private static void geminiText(Context c, List<Block> chunk, Map<Block, Integer> pageOf, List<List<byte[]>> previews) throws Exception {
        // Her sayfa: önce sayfanın görüntüsü, sonra o sayfada okunan satırlar
        JSONArray parts = new JSONArray().put(new JSONObject().put("text", TEXT_PROMPT));
        StringBuilder sb = new StringBuilder();
        long budget = 14L * 1024 * 1024; // istek boyutu sınırı (resimler base64)
        int last = -1;
        for (int i = 0; i < chunk.size(); i++) {
            Block b = chunk.get(i);
            int pg = pageOf.get(b);
            if (pg != last) {
                if (sb.length() > 0) { parts.put(new JSONObject().put("text", sb.toString())); sb.setLength(0); }
                parts.put(new JSONObject().put("text", "=== PAGE " + (pg + 1) + " ==="));
                if (previews != null && pg < previews.size() && previews.get(pg) != null) {
                    for (byte[] jpg : previews.get(pg)) {
                        if (jpg == null || jpg.length == 0) continue;
                        long sz = (jpg.length * 4L) / 3;
                        if (sz > budget) break;
                        budget -= sz;
                        parts.put(new JSONObject().put("inline_data", new JSONObject()
                            .put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpg, Base64.NO_WRAP))));
                    }
                }
                last = pg;
            }
            sb.append(i).append('\t').append(b.src.replace('\n', ' ').replace('\t', ' ')).append('\n');
        }
        if (sb.length() > 0) parts.put(new JSONObject().put("text", sb.toString()));
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)));
        String txt;
        try {
            txt = callFast(TrPrefs.key(c), TrPrefs.model(c), body, 0.5, 120000);
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("geç cevap verdi");
        } catch (java.io.IOException e) {
            throw new Exception("bağlantı yok");
        }
        int s = txt.indexOf('{'), e = txt.lastIndexOf('}');
        if (s < 0 || e <= s) throw new Exception("anlaşılır yanıt gelmedi");
        JSONArray items = new JSONObject(txt.substring(s, e + 1)).optJSONArray("items");
        if (items == null) throw new Exception("anlaşılır yanıt gelmedi");
        int n = chunk.size();
        for (int k = 0; k < items.length(); k++) {
            JSONObject it = items.optJSONObject(k);
            if (it == null) continue;
            int id = it.optInt("id", -1);
            if (id < 0 || id >= n) continue;
            Block b = chunk.get(id);
            int same = it.optInt("same_as", -1);
            if (same >= 0 && same < n && same != id && pageOf.get(chunk.get(same)).equals(pageOf.get(b))) {
                b.mergeInto = chunk.get(same);
                continue;
            }
            if (it.optBoolean("skip", false)) { b.skip = true; continue; }
            b.tr = it.optString("tr", "").trim();
        }
    }

    // ------------------------------------------------------------------ genel yardımcılar (öneriler)

    /** Gemini'ye serbest soru (JSON cevap beklenir). Yedek modeller ve hata yönetimi callFast'ta. */
    static String askGemini(Context c, String prompt, int timeout) throws Exception {
        if (TrPrefs.key(c).isEmpty()) throw new Exception("Gemini anahtarı girilmemiş");
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                .put("parts", new JSONArray().put(new JSONObject().put("text", prompt)))));
        return callFast(TrPrefs.key(c), TrPrefs.model(c), body, 0.6, timeout);
    }

    /** Düz metinleri Türkçeye çevirir: Gemini (tek istek) → olmazsa Google Çeviri. Sıra korunur. */
    static List<String> translatePlain(Context c, List<String> texts) {
        List<String> out = new ArrayList<>();
        if (!TrPrefs.key(c).isEmpty() && !geminiDown()) {
            try {
                StringBuilder p = new StringBuilder("Translate each text into natural, fluent TURKISH (keep names). "
                    + "Answer ONLY with JSON: {\"tr\":[\"...\", ...]} in the same order and count.\n\n");
                JSONArray in = new JSONArray();
                for (String t : texts) in.put(t);
                p.append(in.toString());
                String txt = askGemini(c, p.toString(), 60000);
                JSONArray arr = new JSONObject(txt.substring(txt.indexOf('{'), txt.lastIndexOf('}') + 1)).getJSONArray("tr");
                if (arr.length() == texts.size()) {
                    for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, texts.get(i)));
                    return out;
                }
            } catch (Exception ignored) { }
        }
        for (String t : texts) {
            try { out.add(google(t)); } catch (Exception e) { out.add(t); }
        }
        return out;
    }
}
