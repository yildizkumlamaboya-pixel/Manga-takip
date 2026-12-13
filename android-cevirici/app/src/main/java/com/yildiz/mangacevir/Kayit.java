package com.yildiz.mangacevir;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/** Son olaylar: sorun çıkınca Ayarlar'dan kopyalanıp gönderilebilsin diye. */
final class Kayit {
    private Kayit() { }

    private static final ArrayDeque<String> Q = new ArrayDeque<>();
    private static final SimpleDateFormat F = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);

    static synchronized void add(String s) {
        Q.addLast(F.format(new Date()) + "  " + s);
        while (Q.size() > 200) Q.removeFirst();
    }

    /** En yeni üstte. */
    static synchronized String all() {
        if (Q.isEmpty()) return "(henüz kayıt yok – çeviriyi başlatıp bir sayfada dene)";
        StringBuilder b = new StringBuilder();
        Iterator<String> it = Q.descendingIterator();
        while (it.hasNext()) b.append(it.next()).append('\n');
        return b.toString();
    }
}
