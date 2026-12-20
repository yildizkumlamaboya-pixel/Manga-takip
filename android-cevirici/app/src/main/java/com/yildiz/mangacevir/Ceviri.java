package com.yildiz.mangacevir;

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

/** Ekran görüntüsündeki yazıları bulur, çevirir ve her baloncuğun rengini/iç alanını çıkarır. */
final class Ceviri {
    private Ceviri() { }

    /** Sonuçların gönderildiği yer. show() önizleme için bir kez, son hali için bir kez çağrılabilir. */
    interface Sink {
        void progress(String msg);
        void show(List<Block> blocks, boolean last, String note);
    }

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

    // ------------------------------------------------------------------ ana akış

    /** Ekrandaki çeviri sürerken arka plandaki önceden çeviri bekler. */
    static final java.util.concurrent.atomic.AtomicInteger LIVE = new java.util.concurrent.atomic.AtomicInteger();

    static void run(Context c, Bitmap shot, int topSkip, Rect exclude, Sink sink) throws Exception {
        LIVE.incrementAndGet();
        try {
            runLive(c, shot, topSkip, exclude, sink);
        } finally {
            LIVE.decrementAndGet();
        }
    }

    private static void runLive(Context c, Bitmap shot, int topSkip, Rect exclude, Sink sink) throws Exception {
        sink.progress("OKU");
        long t0 = SystemClock.uptimeMillis();
        List<Block> ocr = ocr(shot, topSkip, exclude);
        for (Block b : ocr) analyze(shot, b);
        int trSeen = STATS.get()[0];
        Kayit.add("Okuma: " + ocr.size() + " yazı" + (trSeen > 0 ? " (+" + trSeen + " Türkçe, dokunulmadı)" : "") + " (" + (SystemClock.uptimeMillis() - t0) + " ms)");
        // Türkçe sayfa: hiçbir şey yapma
        if (ocr.isEmpty() && trSeen > 0) { sink.show(new ArrayList<>(), true, null); return; }
        // Latin harfli yazı yoksa: Japonca / Korece / Çince mi?
        if (ocr.isEmpty()) {
            String sc = detectScript(shot);
            if (!"latin".equals(sc)) {
                ocr = ocr(shot, topSkip, exclude, sc);
                for (Block b : ocr) analyze(shot, b);
                Kayit.add("Okuma (" + sc + "): " + ocr.size() + " yazı");
            }
        }

        String eng = Prefs.engine(c);
        boolean gem = "gemini".equals(eng) && !Prefs.key(c).isEmpty();
        boolean off = "offline".equals(eng);
        Map<String, String> cache = gem ? GEM_CACHE : (off ? OFF_CACHE : FREE_CACHE);

        // hafızadakileri hemen kullan
        List<Block> known = new ArrayList<>(), unknown = new ArrayList<>();
        Map<String, Block> byKey = new HashMap<>();
        for (Block b : ocr) byKey.put(key(b.src), b);
        List<Block> merges = new ArrayList<>();
        Map<Block, String> mergeTo = new HashMap<>();
        for (Block b : ocr) {
            String v = lookup(cache, key(b.src));
            if (v == null) unknown.add(b);
            else if (v.equals(SKIP)) { /* site yazısı vb. */ }
            else if (v.startsWith(MERGE)) { merges.add(b); mergeTo.put(b, v.substring(1)); }
            else { b.tr = v; known.add(b); }
        }
        for (Block b : merges) {
            Block t = byKey.get(mergeTo.get(b));
            if (t != null && known.contains(t)) union(t, b);
            else unknown.add(b);
        }

        Kayit.add("Motor: " + (gem ? "Gemini" : off ? "çevrimdışı" : "Google") + " · hafızadan " + known.size() + ", yeni " + unknown.size());
        if (unknown.isEmpty() && !(gem && ocr.isEmpty())) {
            finish(shot, known);
            sink.show(known, true, null);
            return;
        }

        if (!gem) {
            if (ocr.isEmpty()) throw new Exception("Ekranda okunabilir yazı bulunamadı.");
            sink.progress("TR");
            if (off) {
                if (!offlineReady()) throw new Exception("Çevrimdışı dil paketi inmemiş. Ayarlar'dan \"İndir\"e bas.");
                translateOffline(unknown, OFF_CACHE);
            } else {
                translateFree(unknown);
            }
            List<Block> all = new ArrayList<>(known);
            for (Block b : unknown) if (!b.tr.isEmpty()) all.add(b);
            finish(shot, all);
            sink.show(all, true, null);
            return;
        }

        // Gemini dinleniyorsa (kota/hata) hiç bekletmeden Google Çeviri
        boolean down = geminiDown();
        if (down && ocr.isEmpty()) throw new Exception("Gemini şu an kullanılamıyor; bu sayfada okunabilir Latin harfli yazı yok.");
        List<Block> preview = null;
        if (!unknown.isEmpty() && (down || Prefs.preview(c))) {
            sink.progress("TR");
            preview = new ArrayList<>(known);
            List<Block> pv = new ArrayList<>();
            for (Block b : unknown) pv.add(b.copy());
            translateFree(pv);
            for (Block b : pv) if (!b.tr.isEmpty()) preview.add(b);
            finish(shot, preview);
            sink.show(preview, down, null);
            if (down) return;
        }

        sink.progress("AI");
        long tg = SystemClock.uptimeMillis();
        try {
            List<Block> extra = gemini(c, shot, unknown, ocr.isEmpty(), 12000);
            Kayit.add("Gemini tamam (" + (SystemClock.uptimeMillis() - tg) + " ms)");
            List<Block> all = new ArrayList<>(known);
            all.addAll(record(unknown));
            all.addAll(extra);
            finish(shot, all);
            sink.show(all, true, null);
        } catch (Exception e) {
            String note = markDown(e);
            Kayit.add("Gemini hata (" + (SystemClock.uptimeMillis() - tg) + " ms): " + e.getMessage() + " → Google Çeviri");
            if (preview != null) {
                sink.show(preview, true, note);
            } else if (!unknown.isEmpty()) {
                translateFree(unknown);
                List<Block> all = new ArrayList<>(known);
                for (Block b : unknown) if (!b.tr.isEmpty()) all.add(b);
                finish(shot, all);
                sink.show(all, true, note);
            } else {
                throw e;
            }
        }
    }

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

    /** Gemini kararlarını hafızaya yazar, gösterilecek blokları döner. */
    private static List<Block> record(List<Block> asked) {
        List<Block> keep = new ArrayList<>();
        for (Block b : asked) {
            String k = key(b.src);
            if (b.mergeInto != null) {
                cachePut(GEM_CACHE, k, MERGE + key(b.mergeInto.src));
            } else if (b.skip) {
                cachePut(GEM_CACHE, k, SKIP);
            } else if (!b.tr.isEmpty()) {
                cachePut(GEM_CACHE, k, b.tr);
                keep.add(b);
            }
        }
        for (Block b : asked) if (b.mergeInto != null && keep.contains(b.mergeInto)) union(b.mergeInto, b);
        return keep;
    }

    /**
     * Önceden çeviri: bölüm resminden bir parça. Sadece hafızayı doldurur.
     * Gemini çalışmazsa beklemez, Google Çeviri ile doldurur (sonra Gemini düzelince üstüne yazılır).
     */
    private static long lastPrefetchCall = 0;

    /** Ücretsiz kotayı ekrandaki çeviriye bırakmak için önceden çeviri en sık 5 sn'de bir Gemini'ye gider. */
    private static void paceGemini() throws InterruptedException {
        synchronized (Ceviri.class) {
            long wait = lastPrefetchCall + 5000 - SystemClock.uptimeMillis();
            if (wait > 0) Thread.sleep(wait);
            lastPrefetchCall = SystemClock.uptimeMillis();
        }
    }

    private static void waitForLive() throws InterruptedException {
        long until = SystemClock.uptimeMillis() + 30000;
        while (LIVE.get() > 0 && SystemClock.uptimeMillis() < until) Thread.sleep(150);
    }

    static void prefetchSlice(Context c, Bitmap slice) throws Exception {
        waitForLive();
        List<Block> ocr = ocr(slice, 0, null);
        if (ocr.isEmpty() && STATS.get()[0] == 0) {
            String sc = detectScript(slice);
            if (!"latin".equals(sc)) ocr = ocr(slice, 0, null, sc);
        }
        if (ocr.isEmpty()) return;
        String eng = Prefs.engine(c);
        boolean gem = "gemini".equals(eng) && !Prefs.key(c).isEmpty();
        boolean off = "offline".equals(eng);
        Map<String, String> cache = gem ? GEM_CACHE : (off ? OFF_CACHE : FREE_CACHE);
        List<Block> ask = new ArrayList<>();
        for (Block b : ocr) if (cacheGet(cache, key(b.src)) == null) ask.add(b);
        if (ask.isEmpty()) return;
        if (off) {
            if (offlineReady()) translateOffline(ask, OFF_CACHE);
            return;
        }
        if (gem && !geminiDown()) {
            waitForLive();
            paceGemini();
            try {
                gemini(c, slice, ask, false, 45000);
                record(ask);
                return;
            } catch (Exception e) {
                markDown(e);
                Kayit.add("Önceden çeviri Gemini hata: " + e.getMessage() + " → Google");
            }
        }
        List<Block> free = new ArrayList<>();
        for (Block b : ask) if (cacheGet(FREE_CACHE, key(b.src)) == null) free.add(b);
        translateFree(free);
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
            h.setRequestProperty("User-Agent", PageImages.UA);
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

    private static void finish(Bitmap shot, List<Block> list) {
        for (Block b : list) if (b.area == null) analyze(shot, b);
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

    // ------------------------------------------------------------------ Gemini

    private static final String PROMPT =
        "You are a professional manga/manhwa/manhua scanlation translator. The image is a phone screenshot of a comic page.\n"
      + "Translate the comic's text into natural, fluent, colloquial TURKISH that fits the characters' tone and emotion "
      + "(keep exclamations, keep character and place names unchanged). The Turkish text must fit inside the same bubble, "
      + "so keep it about as short as the original; prefer the shorter natural phrasing.\n"
      + "Below are OCR blocks detected on the image: id, box as [ymin,xmin,ymax,xmax] on a 0-1000 scale, and the OCR text (it may contain errors, use the image to correct them).\n"
      + "For every OCR block output one item:\n"
      + "- If it is comic text (speech bubble, thought, narration box, sign, sound effect): give its Turkish translation in \"tr\".\n"
      + "- If it is NOT part of the comic (phone status bar, browser address bar or buttons, website watermark or credits like \"read on ...\", ads, page number, URL): set \"skip\": true.\n"
      + "- If it is a continuation of another listed block inside the SAME bubble, set \"same_as\" to that block's id and put the complete translation only on that block.\n"
      + "%EXTRA%"
      + "Answer ONLY with JSON in this form:\n"
      + "{\"items\":[{\"id\":0,\"tr\":\"...\",\"skip\":false,\"same_as\":-1}],\"extra\":[{\"box\":[0,0,0,0],\"tr\":\"...\"}]}\n\n"
      + "OCR blocks:\n";

    private static final String EXTRA_ALL =
        "Also list comic text the OCR missed (e.g. Japanese, Korean or Chinese text, stylized sound effects) in \"extra\" with a tight box on the same 0-1000 scale.\n";
    private static final String EXTRA_NONE =
        "Leave \"extra\" empty.\n";

    /** Modeller düşünme ayarını desteklemezse bir daha göndermemek için. */
    private static final Set<String> NO_THINK = new HashSet<>();

    /**
     * Listedeki bloklara karar yazar (tr / skip / mergeInto). Gözden kaçan yazılar için yeni blok listesi döner.
     * @param raw OCR hiçbir şey bulamadıysa (Japonca/Korece ham sayfa) tüm sayfayı ister.
     */
    private static List<Block> gemini(Context c, Bitmap shot, List<Block> ask, boolean raw, int timeout) throws Exception {
        int W = shot.getWidth(), H = shot.getHeight();
        // Yazılar zaten okunduysa resim sadece bağlam için: küçük gönder (çok daha hızlı)
        int maxW = raw ? 1080 : 720;
        Bitmap send = shot;
        if (W > maxW) send = Bitmap.createScaledBitmap(shot, maxW, Math.round(H * (maxW / (float) W)), true);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        send.compress(Bitmap.CompressFormat.JPEG, 85, bo);
        if (send != shot) send.recycle();
        String b64 = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);

        StringBuilder list = new StringBuilder();
        for (int i = 0; i < ask.size(); i++) {
            RectF r = ask.get(i).box;
            list.append(i).append(" [")
                .append(Math.round(r.top * 1000 / H)).append(',')
                .append(Math.round(r.left * 1000 / W)).append(',')
                .append(Math.round(r.bottom * 1000 / H)).append(',')
                .append(Math.round(r.right * 1000 / W)).append("] ")
                .append(JSONObject.quote(ask.get(i).src)).append('\n');
        }
        if (ask.isEmpty()) list.append("(none)\n");
        String prompt = PROMPT.replace("%EXTRA%", raw ? EXTRA_ALL : EXTRA_NONE) + list;

        JSONArray parts = new JSONArray()
            .put(new JSONObject().put("inline_data", new JSONObject().put("mime_type", "image/jpeg").put("data", b64)))
            .put(new JSONObject().put("text", prompt));
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)));

        String model = Prefs.model(c);
        String txt;
        try {
            txt = callFast(Prefs.key(c), model, body, 0.4, timeout);
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("geç cevap verdi");
        } catch (java.io.IOException e) {
            throw new Exception("bağlantı yok");
        }
        int s = txt.indexOf('{'), e = txt.lastIndexOf('}');
        if (s < 0 || e <= s) throw new Exception("anlaşılır yanıt gelmedi");
        JSONObject out = new JSONObject(txt.substring(s, e + 1));

        int n = ask.size();
        JSONArray items = out.optJSONArray("items");
        if (items != null) {
            for (int k = 0; k < items.length(); k++) {
                JSONObject it = items.optJSONObject(k);
                if (it == null) continue;
                int id = it.optInt("id", -1);
                if (id < 0 || id >= n) continue;
                Block b = ask.get(id);
                int same = it.optInt("same_as", -1);
                if (same >= 0 && same < n && same != id) { b.mergeInto = ask.get(same); continue; }
                if (it.optBoolean("skip", false)) { b.skip = true; continue; }
                b.tr = it.optString("tr", "").trim();
            }
            // zincirleme birleştirmeleri ve kendisi birleşmiş hedefleri düzelt
            for (Block b : ask) {
                int guard = 0;
                while (b.mergeInto != null && b.mergeInto.mergeInto != null && guard++ < 10) b.mergeInto = b.mergeInto.mergeInto;
                if (b.mergeInto == b) b.mergeInto = null;
            }
        }

        List<Block> extra = new ArrayList<>();
        JSONArray ex = raw ? out.optJSONArray("extra") : null;
        if (ex != null) {
            for (int k = 0; k < ex.length(); k++) {
                JSONObject it = ex.optJSONObject(k);
                if (it == null) continue;
                JSONArray bx = it.optJSONArray("box");
                String tr = it.optString("tr", "").trim();
                if (bx == null || bx.length() < 4 || tr.isEmpty()) continue;
                RectF r = new RectF(
                    (float) (bx.optDouble(1) * W / 1000), (float) (bx.optDouble(0) * H / 1000),
                    (float) (bx.optDouble(3) * W / 1000), (float) (bx.optDouble(2) * H / 1000));
                r.sort();
                if (r.width() < 8 || r.height() < 8) continue;
                Block b = new Block(r, "");
                b.tr = tr;
                b.lines.add(new RectF(r));
                b.lineH = Math.min(r.height(), 40f);
                extra.add(b);
            }
        }
        return extra;
    }

    /** Düşünmeyi kapatarak (çok daha hızlı) çağırır; model desteklemezse ayarsız tekrar dener. */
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

    // ------------------------------------------------------------------ Türkçe yazıya dokunma

    private static com.google.mlkit.nl.languageid.LanguageIdentifier langId;

    private static synchronized com.google.mlkit.nl.languageid.LanguageIdentifier langId() {
        if (langId == null) langId = com.google.mlkit.nl.languageid.LanguageIdentification.getClient();
        return langId;
    }

    /** Son okumada (bu iş parçacığında): [Türkçe yazı sayısı, toplam yazı sayısı] */
    static final ThreadLocal<int[]> STATS = ThreadLocal.withInitial(() -> new int[2]);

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
}
