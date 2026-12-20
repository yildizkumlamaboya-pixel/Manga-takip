package com.yildiz.mangatakip;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Rect;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

/**
 * İndirilen bölümleri arka planda Türkçeye çevirir. Her resim parça parça okunur, çevrilir ve
 * Türkçe yazı resmin üstüne çizilip "t_000_0.jpg" gibi dosyalara kaydedilir. Okuyucu bu dosyaları
 * gösterir; "tr.json" hangi resmin kaç parçaya çevrildiğini tutar.
 */
final class Tercume {
    private Tercume() { }

    private static final LinkedList<File> Q = new LinkedList<>();
    /** Ayar kapalı olsa da okuyucudaki "Çevir" düğmesiyle istenen bölümler */
    private static final Set<File> FORCE = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private static boolean allowed(Context c, File dir) { return TrPrefs.on(c) || FORCE.contains(dir); }

    /** Okuyucudaki "AI" düğmesi: sadece Gemini ile yeniden çevrilecek bölümler ve sonuçları ("" = tamam, metin = hata). */
    private static final Set<File> AI = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Map<File, String> AI_RESULT = java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    /** Bu bölümü hemen, sadece Gemini (AI) ile yeniden çevir. Eski çeviri, yenisi hazır olana kadar durur. */
    static void enqueueAi(Context c, File dir) {
        AI.add(dir);
        AI_RESULT.remove(dir);
        FORCE.add(dir);
        synchronized (Q) {
            Q.remove(dir);
            Q.addFirst(dir);
            Q.notifyAll();
        }
        ensureWorker(c.getApplicationContext());
    }

    /** AI çevirisi bitmediyse null; bittiyse "" ya da hata metni. */
    static String aiResult(File dir) { return AI_RESULT.get(dir); }

    /** Okuyucudaki "Çevir" düğmesi: bu bölümü hemen (sıranın başında) çevir. */
    static void enqueueNow(Context c, File dir) {
        if (dir == null || (isDone(dir) && !needsUpgrade(c, dir))) return;
        FORCE.add(dir);
        synchronized (Q) {
            if (dir.equals(current)) return;
            Q.remove(dir);
            Q.addFirst(dir);
            Q.notifyAll();
        }
        ensureWorker(c.getApplicationContext());
    }

    /** Bu bölüm şu an çevriliyorsa [çevrilen, toplam], değilse null. */
    static int[] progressOf(File dir) {
        return dir.equals(current) ? new int[]{imgDone, imgTotal} : null;
    }

    /** Bölüm Türkçe olduğu için çevrilmediyse true. */
    static boolean alreadyTurkish(File dir) {
        try {
            File f = new File(dir, "tr.json");
            return f.isFile() && "tr".equals(new JSONObject(Offline.readFile(f)).optString("lang"));
        } catch (Exception e) { return false; }
    }
    private static Thread worker;
    static volatile File current;
    static volatile int imgDone, imgTotal;


    // ------------------------------------------------------------------ kuyruk

    static void enqueue(Context c, File dir, boolean front) {
        if (dir == null || !TrPrefs.on(c) || (isDone(dir) && !needsUpgrade(c, dir))) return;
        synchronized (Q) {
            if (dir.equals(current)) return;
            Q.remove(dir);
            if (front) Q.addFirst(dir); else Q.addLast(dir);
            Q.notifyAll();
        }
        ensureWorker(c.getApplicationContext());
    }

    /** Telefondaki çevrilmemiş tüm bölümleri sıraya koyar. */
    static void enqueueMissing(Context c) {
        if (!TrPrefs.on(c)) return;
        File[] series = Offline.root(c).listFiles();
        if (series == null) return;
        for (File s : series) {
            File[] chs = s.listFiles();
            if (chs == null) continue;
            List<File> list = new ArrayList<>();
            for (File ch : chs) {
                if (ch.isDirectory() && !ch.getName().endsWith(".tmp") && new File(ch, "index.json").isFile()) list.add(ch);
            }
            list.sort((a, b) -> Double.compare(num(a), num(b)));
            for (File ch : list) enqueue(c, ch, false);
        }
    }

    private static double num(File f) {
        try { return Double.parseDouble(f.getName()); } catch (Exception e) { return 1e9; }
    }

    static boolean isDone(File dir) {
        try {
            File f = new File(dir, "tr.json");
            if (!f.isFile()) return false;
            JSONObject o = new JSONObject(Offline.readFile(f));
            // dili / yazı türü kontrol edilmemiş eski çeviriler yeniden bakılır
            return o.optBoolean("done", false) && o.has("lang") && ("tr".equals(o.optString("lang")) || o.has("script"));
        } catch (Exception e) { return false; }
    }

    /** Bu bölümün çevirisini siler ve yeniden sıraya koyar. */
    static void redo(Context c, File dir) {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) if (f.getName().startsWith("t_") || f.getName().equals("tr.json")) f.delete();
        enqueue(c, dir, false);
    }

    /** Tüm çevirileri silip yeniden çevir. */
    static void redoAll(Context c) {
        File[] series = Offline.root(c).listFiles();
        if (series != null) for (File s : series) {
            File[] chs = s.listFiles();
            if (chs != null) for (File ch : chs) {
                File[] fs = ch.listFiles();
                if (fs != null) for (File f : fs) if (f.getName().startsWith("t_") || f.getName().equals("tr.json")) f.delete();
            }
        }
        enqueueMissing(c);
    }

    static String status() {
        File cur = current;
        int waiting;
        synchronized (Q) { waiting = Q.size(); }
        if (cur == null && waiting == 0) return "Bekleyen bölüm yok";
        StringBuilder b = new StringBuilder();
        if (cur != null) b.append("Çevriliyor: bölüm ").append(cur.getName()).append(" (").append(imgDone).append("/").append(imgTotal).append(" resim)");
        if (waiting > 0) b.append(b.length() > 0 ? " · " : "").append(waiting).append(" bölüm sırada");
        return b.toString();
    }

    private static synchronized void ensureWorker(Context app) {
        if (worker != null && worker.isAlive()) return;
        worker = new Thread(() -> loop(app), "turkce-ceviri");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    private static void loop(Context app) {
        while (true) {
            File d;
            synchronized (Q) {
                if (Q.isEmpty()) {
                    try { Q.wait(60000); } catch (InterruptedException e) { return; }
                    if (Q.isEmpty()) { synchronized (Tercume.class) { worker = null; } return; }
                }
                d = Q.removeFirst();
            }
            current = d;
            try {
                if (allowed(app, d)) translateChapter(app, d);
            } catch (Throwable e) {
                Kayit.add("Bölüm " + d.getName() + " çevrilemedi: " + e.getMessage());
            } finally {
                current = null;
                imgDone = imgTotal = 0;
            }
        }
    }

    // ------------------------------------------------------------------ bölüm

    /** Bir parça: hangi resmin, hangi aralığı (ölçekli piksel). */
    private static final class Piece {
        int img, idx, top, bot, wTop, wBot;
    }

    private static final class Img {
        File file;
        String name;
        int scale = 1, W, H, pieces, pieceH;
        int processed;
        List<Block> blocks = new ArrayList<>();
        List<byte[]> previews = new ArrayList<>(); // Gemini'ye gidecek küçük sayfa görüntüleri
    }

    private static void translateChapter(Context c, File dir) throws Exception {
        File idxF = new File(dir, "index.json");
        if (!idxF.isFile()) return;
        JSONArray urls = new JSONObject(Offline.readFile(idxF)).optJSONArray("images");
        if (urls == null || urls.length() == 0) return; // sayfa olarak kaydedilmiş bölüm
        File trF = new File(dir, "tr.json");
        JSONObject tr = trF.isFile() ? new JSONObject(Offline.readFile(trF)) : new JSONObject();
        JSONObject pages = tr.optJSONObject("pages");
        if (pages == null) pages = new JSONObject();
        // Bölüm zaten Türkçe mi? (sadece ilk sayfalar okunur, çeviri yapılmaz, kota harcanmaz)
        if (!tr.has("lang")) {
            if (chapterTurkish(dir, urls)) {
                clear(dir);
                JSONObject t = new JSONObject().put("v", 2).put("lang", "tr").put("done", true).put("pages", new JSONObject());
                write(trF, t.toString());
                Kayit.add("Bölüm " + dir.getName() + " zaten Türkçe: çevrilmedi");
                return;
            }
            tr.put("lang", "other");
            tr.put("v", 2);
            write(trF, tr.toString());
        }
        // Yazı türü: Latin harfli mi, Japonca/Korece/Çince mi? (ham bölümler için doğru okuyucu)
        boolean redo = false;
        if (!tr.has("script")) {
            String sc = chapterScript(dir, urls);
            tr.put("script", sc);
            if (!"latin".equals(sc) && tr.optBoolean("done", false)) {
                // eskiden yazısı okunamadığı için boş geçilen ham bölüm: baştan çevir
                redo = true;
                tr.put("done", false);
            }
            write(trF, tr.toString());
            if (!"latin".equals(sc)) Kayit.add("Bölüm " + dir.getName() + ": " + scriptName(sc) + " ham bölüm");
        }
        String script = tr.optString("script", "latin");
        boolean ai = AI.remove(dir);
        boolean upgrade = tr.optBoolean("done", false) && needsUpgrade(c, tr);
        if (tr.optBoolean("done", false) && !upgrade && !ai) return;
        upgrade = upgrade || redo || ai;
        if (upgrade) {
            tr.put("upgradeTried", System.currentTimeMillis());
            tr.put("tvTried", TV);
            write(trF, tr.toString());
            Kayit.add("Bölüm " + dir.getName() + " yeni yöntemle yeniden çevriliyor (önceki: " + tr.optString("engine") + ")");
        }
        Set<String> engines = new LinkedHashSet<>();
        if (!upgrade && tr.optString("engine", "").length() > 0) engines.addAll(Arrays.asList(tr.optString("engine").split(",")));

        // resimleri ve parçaları hazırla
        List<Img> imgs = new ArrayList<>();
        List<Piece> pieces = new ArrayList<>();
        for (int i = 0; i < urls.length(); i++) {
            String u = urls.optString(i);
            String name = u.substring(u.lastIndexOf('/') + 1);
            if (!upgrade && pages.has(name)) continue;
            File f = new File(dir, name);
            Img im = new Img();
            im.file = f;
            im.name = name;
            BitmapFactory.Options bo = new BitmapFactory.Options();
            bo.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), bo);
            if (!f.isFile() || bo.outWidth < 100 || bo.outHeight < 100) { pages.put(name, 0); continue; }
            im.scale = bo.outWidth > 1600 ? 2 : 1;
            im.W = bo.outWidth / im.scale;
            im.H = bo.outHeight / im.scale;
            int pieceH = Math.max(Math.round(im.W * 2.5f), 1800);
            if (im.H <= pieceH * 1.3f) pieceH = im.H;
            int n = (im.H + pieceH - 1) / pieceH;
            pieceH = (im.H + n - 1) / n; // eşit parçalar: sonda küçük kırıntı kalmasın
            int m = Math.min(pieceH / 4, 600);
            im.pieces = n;
            im.pieceH = pieceH;
            for (int j = 0; j < n; j++) {
                Piece p = new Piece();
                p.img = imgs.size();
                p.idx = j;
                p.top = j * pieceH;
                p.bot = Math.min(im.H, p.top + pieceH);
                p.wTop = Math.max(0, p.top - m);
                p.wBot = Math.min(im.H, p.bot + m);
                pieces.add(p);
            }
            imgs.add(im);
        }
        imgTotal = imgs.size() * 2;
        imgDone = 0;
        if (imgs.isEmpty()) { finishChapter(trF, tr, pages, engines); return; }
        Kayit.add("Bölüm " + dir.getName() + ": " + imgs.size() + " resim okunuyor");

        // 1) yazıları telefonda oku (internet/kota gerekmez)
        boolean wantPreview = ai || ("gemini".equals(TrPrefs.engine(c)) && !TrPrefs.key(c).isEmpty() && !Ceviri.geminiDown());
        for (Piece p : pieces) {
            if (!dir.isDirectory() || !allowed(c, dir)) return;
            Img im = imgs.get(p.img);
            Bitmap bm = region(im, p.wTop, p.wBot, false);
            try {
                for (Block b : Ceviri.readWindow(bm, p.wTop, script)) {
                    float cy = b.box.centerY();
                    if (cy >= p.top && cy < p.bot) im.blocks.add(b);
                }
                if (wantPreview) im.previews.add(preview(bm, p.top - p.wTop, p.bot - p.top));
            } finally {
                bm.recycle();
            }
            im.processed++;
            if (im.processed == im.pieces) imgDone++;
        }

        // 2) bölümün bütün yazılarını tek istekte çevir (bağlamla, tutarlı)
        List<List<Block>> all = new ArrayList<>();
        List<List<byte[]>> pv = new ArrayList<>();
        for (Img im : imgs) { all.add(im.blocks); pv.add(im.previews); }
        if (ai) {
            try {
                engines.clear();
                engines.add(Ceviri.translateChapterTexts(c, all, pv, true));
            } catch (Exception e) {
                AI_RESULT.put(dir, e.getMessage() == null ? "bilinmeyen hata" : e.getMessage());
                return; // eski çeviri olduğu gibi kalır
            }
        } else {
            engines.add(Ceviri.translateChapterTexts(c, all, wantPreview ? pv : null));
        }
        for (Img im : imgs) im.previews = null;

        // 3) Türkçeyi resimlere çiz ve kaydet
        for (Img im : imgs) {
            if (!dir.isDirectory()) return;
            List<Block> keep = new ArrayList<>();
            for (Block b : im.blocks) if (!b.skip && b.mergeInto == null && b.tr != null && !b.tr.isEmpty()) keep.add(b);
            im.blocks = keep;
            int saved = render(dir, im);
            pages.put(im.name, saved);
            tr.put("pages", pages);
            tr.put("engine", join(engines));
            write(trF, tr.toString());
            im.blocks = null;
            imgDone++;
        }
        finishChapter(trF, tr, pages, engines);
        if (ai) AI_RESULT.put(dir, "");
        Kayit.add("Bölüm " + dir.getName() + " çevrildi (" + join(engines) + ")");
    }

    /** Google/çevrimdışı ile çevrilmiş bölüm, Gemini kullanılabilir olunca yeniden (daha iyi) çevrilsin mi? */
    /** Çeviri yöntemi sürümü: 3 = Gemini tam bölüm + sayfa resimleri + Türkçe yer adları. Eskiler yeniden çevrilir. */
    static final int TV = 3;

    static boolean needsUpgrade(Context c, JSONObject tr) {
        if (!"other".equals(tr.optString("lang"))) return false;
        if (!"gemini".equals(TrPrefs.engine(c)) || TrPrefs.key(c).isEmpty() || Ceviri.geminiDown()) return false;
        // eski yöntemle çevrilmiş: yeni yöntemle bir kez hemen dene
        if (tr.optInt("tv", 0) < TV && tr.optInt("tvTried", 0) < TV) return true;
        // Google/çevrimdışı ile kalmış: Gemini'yi 6 saatte bir yeniden dene
        return !tr.optString("engine", "").contains("gemini")
            && System.currentTimeMillis() - tr.optLong("upgradeTried", 0) > 6 * 3600 * 1000L;
    }

    static boolean needsUpgrade(Context c, File dir) {
        try {
            File f = new File(dir, "tr.json");
            return f.isFile() && needsUpgrade(c, new JSONObject(Offline.readFile(f)));
        } catch (Exception e) { return false; }
    }

    /** Parçanın asıl kısmından küçük bir JPEG (Gemini baloncukları kendisi de okusun diye). */
    private static byte[] preview(Bitmap bm, int y, int h) {
        try {
            y = Math.max(0, Math.min(y, bm.getHeight() - 1));
            h = Math.max(1, Math.min(h, bm.getHeight() - y));
            Bitmap core = Bitmap.createBitmap(bm, 0, y, bm.getWidth(), h);
            int w = Math.min(640, core.getWidth());
            Bitmap small = w == core.getWidth() ? core
                : Bitmap.createScaledBitmap(core, w, Math.max(1, Math.round(core.getHeight() * (w / (float) core.getWidth()))), true);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 75, bo);
            if (small != core) small.recycle();
            if (core != bm) core.recycle();
            return bo.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    /** Bölüm hangi motorla çevrildi ("gemini", "google", …); bilinmiyorsa "". */
    static String engineOf(File dir) {
        try {
            File f = new File(dir, "tr.json");
            return f.isFile() ? new JSONObject(Offline.readFile(f)).optString("engine", "") : "";
        } catch (Exception e) { return ""; }
    }

    /** Bölümün ilk sayfalarına bakıp yazı türünü bulur (çoğunluk). */
    private static String chapterScript(File dir, JSONArray urls) {
        java.util.Map<String, Integer> votes = new java.util.HashMap<>();
        for (int i = 0; i < urls.length() && i < 4; i++) {
            try {
                String u = urls.optString(i);
                File f = new File(dir, u.substring(u.lastIndexOf('/') + 1));
                if (!f.isFile()) continue;
                BitmapFactory.Options bo = new BitmapFactory.Options();
                bo.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), bo);
                if (bo.outWidth < 100 || bo.outHeight < 100) continue;
                Img im = new Img();
                im.file = f;
                im.scale = bo.outWidth > 1600 ? 2 : 1;
                im.W = bo.outWidth / im.scale;
                im.H = bo.outHeight / im.scale;
                Bitmap bm = region(im, 0, Math.min(im.H, Math.max(Math.round(im.W * 2.5f), 1800)), false);
                try {
                    String sc = Ceviri.detectScript(bm);
                    votes.put(sc, votes.getOrDefault(sc, 0) + 1);
                } finally {
                    bm.recycle();
                }
            } catch (Exception ignored) { }
        }
        String best = "latin";
        int bn = 0;
        for (java.util.Map.Entry<String, Integer> e : votes.entrySet()) {
            if (e.getValue() > bn || (e.getValue() == bn && !"latin".equals(e.getKey()))) { best = e.getKey(); bn = e.getValue(); }
        }
        return best;
    }

    static String scriptName(String sc) {
        return "ja".equals(sc) ? "Japonca" : "ko".equals(sc) ? "Korece" : "zh".equals(sc) ? "Çince" : "Latin";
    }

    /** Bölümün ilk sayfalarındaki yazıların çoğu Türkçe mi? */
    private static boolean chapterTurkish(File dir, JSONArray urls) {
        int trN = 0, all = 0;
        for (int i = 0; i < urls.length() && i < 6; i++) {
            try {
                String u = urls.optString(i);
                File f = new File(dir, u.substring(u.lastIndexOf('/') + 1));
                if (!f.isFile()) continue;
                BitmapFactory.Options bo = new BitmapFactory.Options();
                bo.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), bo);
                if (bo.outWidth < 100 || bo.outHeight < 100) continue;
                Img im = new Img();
                im.file = f;
                im.scale = bo.outWidth > 1600 ? 2 : 1;
                im.W = bo.outWidth / im.scale;
                im.H = bo.outHeight / im.scale;
                Bitmap bm = region(im, 0, Math.min(im.H, Math.max(Math.round(im.W * 2.5f), 1800)), false);
                try {
                    int[] st = Ceviri.languageStats(bm);
                    trN += st[0];
                    all += st[1];
                } finally {
                    bm.recycle();
                }
                if (all >= 8) break; // yeterince yazı görüldü
            } catch (Exception ignored) { }
        }
        return all >= 2 && trN * 10 >= all * 6; // yazıların %60'ı Türkçe
    }

    private static void clear(File dir) {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) if (f.getName().startsWith("t_")) f.delete();
    }

    private static void finishChapter(File trF, JSONObject tr, JSONObject pages, Set<String> engines) throws Exception {
        if (!trF.getParentFile().isDirectory()) return;
        tr.put("pages", pages);
        tr.put("done", true);
        tr.put("engine", join(engines));
        tr.put("tv", TV);
        write(trF, tr.toString());
    }

    private static String join(Set<String> s) {
        StringBuilder b = new StringBuilder();
        for (String x : s) { if (x.isEmpty()) continue; if (b.length() > 0) b.append(','); b.append(x); }
        return b.toString();
    }

    /** Resmi çevrilmiş parçalar halinde kaydeder; çevrilecek yazı yoksa 0 (orijinali gösterilir). */
    private static int render(File dir, Img im) throws Exception {
        if (im.blocks.isEmpty()) return 0;
        Cizim.prepare(im.blocks, im.W, im.H);
        String stem = im.name.contains(".") ? im.name.substring(0, im.name.lastIndexOf('.')) : im.name;
        int pieceH = im.pieceH; // parça sınırları translateChapter'daki ile aynı
        for (int j = 0; j < im.pieces; j++) {
            int top = j * pieceH, bot = Math.min(im.H, top + pieceH);
            Bitmap bm = region(im, top, bot, true);
            try {
                Canvas cv = new Canvas(bm);
                Cizim.draw(cv, im.blocks, top, bot - top);
                File out = new File(dir, "t_" + stem + "_" + j + ".jpg");
                File tmp = new File(dir, out.getName() + ".tmp");
                try (OutputStream os = new FileOutputStream(tmp)) {
                    bm.compress(Bitmap.CompressFormat.JPEG, 92, os);
                }
                if (!tmp.renameTo(out)) { tmp.delete(); throw new Exception("kaydedilemedi"); }
            } finally {
                bm.recycle();
            }
        }
        return im.pieces;
    }

    /** Resmin [top, bot) aralığını (ölçekli piksel) çözer. */
    @SuppressWarnings("deprecation")
    private static Bitmap region(Img im, int top, int bot, boolean mutable) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        o.inSampleSize = im.scale;
        Bitmap bm = null;
        try {
            BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(im.file.getPath(), false);
            try {
                int fullW = im.W * im.scale;
                bm = dec.decodeRegion(new Rect(0, top * im.scale, fullW, Math.min(bot * im.scale, dec.getHeight())), o);
            } finally {
                dec.recycle();
            }
        } catch (Exception e) {
            bm = null;
        }
        if (bm == null) {
            // bu biçim parça parça çözülemiyor (ör. AVIF): tamamını çözüp kes
            Bitmap full = BitmapFactory.decodeFile(im.file.getPath(), o);
            if (full == null) throw new Exception("resim çözülemedi");
            int b = Math.min(bot, full.getHeight());
            int t = Math.min(top, Math.max(0, b - 1));
            bm = Bitmap.createBitmap(full, 0, t, full.getWidth(), Math.max(1, b - t));
            if (bm != full) full.recycle();
        }
        if (mutable && !bm.isMutable()) {
            Bitmap m = bm.copy(Bitmap.Config.ARGB_8888, true);
            bm.recycle();
            bm = m;
        } else if (!mutable && bm.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap m = bm.copy(Bitmap.Config.ARGB_8888, false);
            bm.recycle();
            bm = m;
        }
        return bm;
    }

    private static void write(File f, String s) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        Offline.writeFile(tmp, s);
        if (!tmp.renameTo(f)) { tmp.delete(); throw new Exception("kaydedilemedi"); }
    }

    /** Okuyucu için: bu bölümde hangi resim kaç parçaya çevrildi (yoksa null). */
    static JSONObject pages(File dir) {
        try {
            File f = new File(dir, "tr.json");
            if (!f.isFile()) return null;
            return new JSONObject(Offline.readFile(f)).optJSONObject("pages");
        } catch (Exception e) { return null; }
    }
}
