package com.yildiz.mangacevir;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Ekran görüntüsündeki yazıları bulur, çevirir ve her baloncuğun rengini/sınırını çıkarır. */
final class Ceviri {
    private Ceviri() { }

    static final class Result {
        final List<Block> blocks;
        final String note;
        Result(List<Block> b, String n) { blocks = b; note = n; }
    }

    interface Progress { void on(String msg); }

    private static TextRecognizer recognizer;
    private static Translator offline;
    private static final Locale TR = new Locale("tr", "TR");

    private static synchronized TextRecognizer recognizer() {
        if (recognizer == null) recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        return recognizer;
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
        try {
            return Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(
                new TranslateRemoteModel.Builder(TranslateLanguage.TURKISH).build()), 10, TimeUnit.SECONDS);
        } catch (Exception e) { return false; }
    }

    /** Çevrimdışı paketi indirir (arka planda çağır). */
    static void downloadOffline() throws Exception {
        Tasks.await(offline().downloadModelIfNeeded(new DownloadConditions.Builder().build()), 10, TimeUnit.MINUTES);
    }

    // ------------------------------------------------------------------ ana akış

    static Result run(Context c, Bitmap shot, int topSkip, Progress pg) throws Exception {
        pg.on("OKU");
        List<Block> ocr = ocr(shot, topSkip);
        String engine = Prefs.engine(c);
        String note = null;
        List<Block> out;

        if ("gemini".equals(engine) && !Prefs.key(c).isEmpty()) {
            pg.on("AI");
            try {
                out = gemini(c, shot, ocr);
            } catch (Exception e) {
                if (!ocr.isEmpty() && offlineReady()) {
                    note = "Gemini çalışmadı (" + e.getMessage() + "), çevrimdışı çeviri kullanıldı.";
                    pg.on("TR");
                    out = translateOffline(ocr);
                } else {
                    throw e;
                }
            }
        } else {
            if (ocr.isEmpty()) throw new Exception("Ekranda okunabilir yazı bulunamadı.");
            if (!offlineReady()) throw new Exception("Çevrimdışı dil paketi inmemiş. Uygulamayı açıp \"İndir\"e bas.");
            pg.on("TR");
            out = translateOffline(ocr);
        }

        pg.on("...");
        for (Block b : out) {
            if (b.upper) b.tr = b.tr.toUpperCase(TR);
            analyze(shot, b);
        }
        return new Result(out, note);
    }

    // ------------------------------------------------------------------ yazı okuma

    private static List<Block> ocr(Bitmap shot, int topSkip) throws Exception {
        Text t = Tasks.await(recognizer().process(InputImage.fromBitmap(shot, 0)), 30, TimeUnit.SECONDS);
        List<Block> list = new ArrayList<>();
        for (Text.TextBlock tb : t.getTextBlocks()) {
            Rect bb = tb.getBoundingBox();
            if (bb == null) continue;
            String s = clean(tb.getText());
            if (junk(s)) continue;
            if (bb.exactCenterY() < topSkip) continue; // durum çubuğu (saat, pil)
            Block b = new Block(new RectF(bb), s);
            float sum = 0; int n = 0;
            for (Text.Line ln : tb.getLines()) {
                Rect lb = ln.getBoundingBox();
                if (lb == null) continue;
                b.lines.add(new RectF(lb));
                sum += lb.height(); n++;
            }
            if (b.lines.isEmpty()) b.lines.add(new RectF(bb));
            b.lineH = n > 0 ? sum / n : bb.height();
            list.add(b);
        }
        merge(list);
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

    private static List<Block> translateOffline(List<Block> ocr) throws Exception {
        Translator t = offline();
        List<Block> out = new ArrayList<>();
        for (Block b : ocr) {
            String r = Tasks.await(t.translate(sentenceCase(b.src)), 30, TimeUnit.SECONDS);
            if (r == null || r.trim().isEmpty()) continue;
            b.tr = r.trim();
            out.add(b);
        }
        return out;
    }

    // ------------------------------------------------------------------ Gemini

    private static final String PROMPT =
        "You are a professional manga/manhwa/manhua scanlation translator. The image is a phone screenshot of a comic page.\n"
      + "Translate the comic's text into natural, fluent, colloquial TURKISH that fits the characters' tone and emotion "
      + "(keep exclamations, keep character and place names unchanged). Keep translations about as short as the original so they fit inside the same bubble.\n"
      + "Below are OCR blocks detected on the image: id, box as [ymin,xmin,ymax,xmax] on a 0-1000 scale, and the OCR text (it may contain errors, use the image to correct them).\n"
      + "For every OCR block output one item:\n"
      + "- If it is comic text (speech bubble, thought, narration box, sign, sound effect): give its Turkish translation in \"tr\".\n"
      + "- If it is NOT part of the comic (phone status bar, browser address bar or buttons, website watermark, ads, page number, URL): set \"skip\": true.\n"
      + "- If it is a continuation of another block inside the SAME bubble, set \"same_as\" to that block's id and put the complete translation only on that block.\n"
      + "Also list comic text the OCR missed (e.g. Japanese, Korean or Chinese text, stylized sound effects) in \"extra\" with a tight box on the same 0-1000 scale.\n"
      + "Answer ONLY with JSON in this form:\n"
      + "{\"items\":[{\"id\":0,\"tr\":\"...\",\"skip\":false,\"same_as\":-1}],\"extra\":[{\"box\":[0,0,0,0],\"tr\":\"...\"}]}\n\n"
      + "OCR blocks:\n";

    private static List<Block> gemini(Context c, Bitmap shot, List<Block> ocr) throws Exception {
        int W = shot.getWidth(), H = shot.getHeight();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        shot.compress(Bitmap.CompressFormat.JPEG, 90, bo);
        String b64 = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);

        StringBuilder list = new StringBuilder();
        for (int i = 0; i < ocr.size(); i++) {
            RectF r = ocr.get(i).box;
            list.append(i).append(" [")
                .append(Math.round(r.top * 1000 / H)).append(',')
                .append(Math.round(r.left * 1000 / W)).append(',')
                .append(Math.round(r.bottom * 1000 / H)).append(',')
                .append(Math.round(r.right * 1000 / W)).append("] ")
                .append(JSONObject.quote(ocr.get(i).src)).append('\n');
        }
        if (ocr.isEmpty()) list.append("(none)\n");

        JSONArray parts = new JSONArray()
            .put(new JSONObject().put("inline_data", new JSONObject().put("mime_type", "image/jpeg").put("data", b64)))
            .put(new JSONObject().put("text", PROMPT + list));
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", new JSONObject().put("responseMimeType", "application/json").put("temperature", 0.4));

        String txt = callGemini(Prefs.key(c), Prefs.model(c), body, 90000);
        int s = txt.indexOf('{'), e = txt.lastIndexOf('}');
        if (s < 0 || e <= s) throw new Exception("Gemini anlaşılır bir yanıt vermedi");
        JSONObject out = new JSONObject(txt.substring(s, e + 1));

        int n = ocr.size();
        boolean[] keep = new boolean[n];
        JSONArray items = out.optJSONArray("items");
        if (items != null) {
            // önce birleştirmeler
            for (int k = 0; k < items.length(); k++) {
                JSONObject it = items.optJSONObject(k);
                if (it == null) continue;
                int id = it.optInt("id", -1), same = it.optInt("same_as", -1);
                if (id < 0 || id >= n || same < 0 || same >= n || same == id) continue;
                Block t = ocr.get(same), f = ocr.get(id);
                t.box.union(f.box);
                t.lines.addAll(f.lines);
                t.upper = t.upper || f.upper;
            }
            for (int k = 0; k < items.length(); k++) {
                JSONObject it = items.optJSONObject(k);
                if (it == null) continue;
                int id = it.optInt("id", -1);
                if (id < 0 || id >= n) continue;
                int same = it.optInt("same_as", -1);
                if (same >= 0 && same < n && same != id) { keep[id] = false; continue; }
                if (it.optBoolean("skip", false)) continue;
                String tr = it.optString("tr", "").trim();
                if (!tr.isEmpty()) { ocr.get(id).tr = tr; keep[id] = true; }
            }
        }
        List<Block> res = new ArrayList<>();
        for (int i = 0; i < n; i++) if (keep[i] && !ocr.get(i).tr.isEmpty()) res.add(ocr.get(i));

        JSONArray extra = out.optJSONArray("extra");
        if (extra != null) {
            for (int k = 0; k < extra.length(); k++) {
                JSONObject it = extra.optJSONObject(k);
                if (it == null) continue;
                JSONArray bx = it.optJSONArray("box");
                String tr = it.optString("tr", "").trim();
                if (bx == null || bx.length() < 4 || tr.isEmpty()) continue;
                RectF r = new RectF(
                    (float) (bx.optDouble(1) * W / 1000), (float) (bx.optDouble(0) * H / 1000),
                    (float) (bx.optDouble(3) * W / 1000), (float) (bx.optDouble(2) * H / 1000));
                r.sort();
                if (r.width() < 8 || r.height() < 8) continue;
                boolean dup = false;
                for (Block b : res) if (RectF.intersects(b.box, r)) { dup = true; break; }
                if (dup) continue;
                Block b = new Block(r, "");
                b.tr = tr;
                b.lines.add(new RectF(r));
                b.lineH = Math.min(r.height(), 40f);
                res.add(b);
            }
        }
        return res;
    }

    /** Ayarlardaki "Dene" düğmesi: anahtar ve model çalışıyor mu? */
    static String testKey(String key, String model) throws Exception {
        JSONObject body = new JSONObject()
            .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                .put("parts", new JSONArray().put(new JSONObject().put("text", "Translate to Turkish, answer with the translation only: What did you say?!")))));
        return callGemini(key, model, body, 30000).trim();
    }

    private static String callGemini(String key, String model, JSONObject body, int readTimeout) throws Exception {
        URL u = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent");
        HttpURLConnection h = (HttpURLConnection) u.openConnection();
        try {
            h.setRequestMethod("POST");
            h.setDoOutput(true);
            h.setConnectTimeout(20000);
            h.setReadTimeout(readTimeout);
            h.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            h.setRequestProperty("x-goog-api-key", key);
            try (OutputStream os = h.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = h.getResponseCode();
            InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
            String resp = in == null ? "" : readAll(in);
            if (code != 200) throw new Exception(errorText(code, resp, model));
            JSONObject r = new JSONObject(resp);
            JSONArray cands = r.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) {
                JSONObject fb = r.optJSONObject("promptFeedback");
                String why = fb != null ? fb.optString("blockReason", "") : "";
                throw new Exception("Gemini yanıt vermedi" + (why.isEmpty() ? "" : " (" + why + ")"));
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
            if (sb.length() == 0) throw new Exception("Gemini boş yanıt verdi");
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
        if (code == 429) return "Gemini kotası doldu, biraz bekleyip tekrar dene";
        if (code >= 500) return "Gemini şu an yoğun, tekrar dene";
        return "Gemini hatası " + code + (msg.isEmpty() ? "" : ": " + (msg.length() > 120 ? msg.substring(0, 120) : msg));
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
     * Baloncuğun zemin rengini ve yazı rengini bulur, zemin rengine taşma doldurması yaparak
     * baloncuğun sınırını çıkarır. Böylece İngilizce yazı zemin rengiyle silinir ve Türkçesi
     * baloncuğun ortasına yerleştirilir.
     */
    static void analyze(Bitmap shot, Block b) {
        int W = shot.getWidth(), H = shot.getHeight();
        RectF bx = b.box;
        if (b.lineH <= 0) b.lineH = Math.max(12f, bx.height());
        float m = Math.max(bx.width(), bx.height()) * 0.9f + 24f;
        int wl = clamp((int) (bx.left - m), 0, W - 1);
        int wt = clamp((int) (bx.top - m), 0, H - 1);
        int wr = clamp((int) (bx.right + m), wl + 1, W);
        int wb = clamp((int) (bx.bottom + m), wt + 1, H);
        int ww = wr - wl, wh = wb - wt;
        b.area = new RectF(bx);
        if (ww < 6 || wh < 6) return;
        int[] px = new int[ww * wh];
        shot.getPixels(px, 0, ww, wl, wt, ww, wh);

        // yazı kutusu (pencere koordinatında, biraz genişletilmiş)
        int pad = Math.max(2, Math.round(b.lineH * 0.18f));
        int il = clamp((int) bx.left - wl - pad, 0, ww - 1), it = clamp((int) bx.top - wt - pad, 0, wh - 1);
        int ir = clamp((int) bx.right - wl + pad, il + 1, ww), ib = clamp((int) bx.bottom - wt + pad, it + 1, wh);

        // 1) zemin rengi: kutunun hemen dışındaki halkadaki en sık renk
        int ring = Math.max(4, Math.round(b.lineH * 0.6f));
        int rl = clamp(il - ring, 0, ww - 1), rt = clamp(it - ring, 0, wh - 1);
        int rr = clamp(ir + ring, rl + 1, ww), rb = clamp(ib + ring, rt + 1, wh);
        int[] cnt = new int[4096];
        long[] sr = new long[4096], sg = new long[4096], sbl = new long[4096];
        for (int y = rt; y < rb; y++) {
            for (int x = rl; x < rr; x++) {
                if (x >= il && x < ir && y >= it && y < ib) continue;
                int p = px[y * ww + x];
                int q = ((Color.red(p) >> 4) << 8) | ((Color.green(p) >> 4) << 4) | (Color.blue(p) >> 4);
                cnt[q]++; sr[q] += Color.red(p); sg[q] += Color.green(p); sbl[q] += Color.blue(p);
            }
        }
        int best = -1;
        for (int q = 0; q < 4096; q++) if (best < 0 || cnt[q] > cnt[best]) best = q;
        if (best >= 0 && cnt[best] > 0) {
            b.bg = Color.rgb((int) (sr[best] / cnt[best]), (int) (sg[best] / cnt[best]), (int) (sbl[best] / cnt[best]));
        }

        // 2) yazı rengi: kutu içinde zeminden en farklı pikseller
        int maxD = 0;
        for (int y = it; y < ib; y++) for (int x = il; x < ir; x++) maxD = Math.max(maxD, dist(px[y * ww + x], b.bg));
        long fr = 0, fgc = 0, fb = 0; int fn = 0;
        for (int y = it; y < ib; y++) {
            for (int x = il; x < ir; x++) {
                int p = px[y * ww + x];
                if (dist(p, b.bg) >= maxD * 0.7f) { fr += Color.red(p); fgc += Color.green(p); fb += Color.blue(p); fn++; }
            }
        }
        if (fn > 0) b.fg = Color.rgb((int) (fr / fn), (int) (fgc / fn), (int) (fb / fn));
        if (dist(b.fg, b.bg) < 200) b.fg = lum(b.bg) > 140 ? 0xFF111111 : 0xFFFFFFFF;

        // 3) baloncuğu bul: zemin rengine benzeyen alanı yazı kutusundan başlayarak doldur
        final int tol = 70;
        boolean[] seen = new boolean[ww * wh];
        int[] queue = new int[ww * wh];
        int head = 0, tail = 0;
        for (int y = it; y < ib; y++) for (int x = il; x < ir; x++) { int i = y * ww + x; seen[i] = true; queue[tail++] = i; }
        int minX = il, maxX = ir - 1, minY = it, maxY = ib - 1, filled = tail;
        boolean edge = false;
        while (head < tail) {
            int i = queue[head++];
            int x = i % ww, y = i / ww;
            if (x == 0 || y == 0 || x == ww - 1 || y == wh - 1) {
                // pencere kenarına ulaştıysa ve ekran kenarı değilse kapalı baloncuk değil
                boolean screenEdge = (x == 0 && wl == 0) || (y == 0 && wt == 0) || (x == ww - 1 && wr == W) || (y == wh - 1 && wb == H);
                if (!screenEdge) { edge = true; break; }
            }
            for (int k = 0; k < 4; k++) {
                int nx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), ny = y + (k == 2 ? 1 : k == 3 ? -1 : 0);
                if (nx < 0 || ny < 0 || nx >= ww || ny >= wh) continue;
                int j = ny * ww + nx;
                if (seen[j]) continue;
                seen[j] = true;
                if (dist(px[j], b.bg) > tol) continue;
                queue[tail++] = j;
                filled++;
                if (nx < minX) minX = nx; if (nx > maxX) maxX = nx;
                if (ny < minY) minY = ny; if (ny > maxY) maxY = ny;
            }
        }

        if (!edge && filled > (ir - il) * (ib - it) * 1.15f) {
            b.bubble = true;
            float bw = maxX - minX, bh = maxY - minY;
            // oval baloncukta köşeler dışarıda kalır: iç kısmı kullan
            RectF inner = new RectF(wl + minX + bw * 0.14f, wt + minY + bh * 0.13f,
                wl + maxX - bw * 0.14f, wt + maxY - bh * 0.13f);
            inner.union(bx);
            b.area = inner;
        } else {
            b.bubble = false;
            RectF a = new RectF(bx);
            a.inset(-b.lineH * 0.3f, -b.lineH * 0.25f);
            b.area = a;
        }
    }
}
