package com.yildiz.mangacevir;

import android.graphics.RectF;
import android.text.StaticLayout;

import java.util.ArrayList;
import java.util.List;

/** Ekranda bulunan tek bir yazı parçası (genelde bir baloncuk). Koordinatlar ekran pikselidir. */
final class Block {
    final RectF box;                         // yazının kapladığı alan
    final List<RectF> lines = new ArrayList<>(); // silinecek satırlar
    String src;                              // orijinal yazı
    String tr = "";                          // Türkçesi
    float lineH;                             // ortalama satır yüksekliği
    boolean upper;                           // orijinal büyük harfle mi yazılmış

    // analyze() doldurur
    int bg = 0xFFFFFFFF;                     // baloncuğun zemin rengi
    int fg = 0xFF111111;                     // yazı rengi
    RectF area;                              // Türkçenin sığdırılacağı alan
    boolean bubble;                          // kapalı bir baloncuk bulundu mu

    // ResultView kullanır
    boolean showSrc;
    RectF rect;
    StaticLayout layout;
    boolean needBack;

    Block(RectF box, String src) {
        this.box = box;
        this.src = src;
    }
}
