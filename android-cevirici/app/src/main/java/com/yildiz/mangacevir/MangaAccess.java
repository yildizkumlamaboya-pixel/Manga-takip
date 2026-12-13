package com.yildiz.mangacevir;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;
import java.util.Locale;

/**
 * Erişilebilirlik hizmeti:
 * 1) Çeviri katmanını "güvenilir" pencere olarak açar; katman açıkken sayfa kaydırılabilir.
 * 2) Sayfa kaydırılınca haber verir; çeviri gizlenir, durunca yeniden çevrilir.
 * 3) Tarayıcının adres çubuğundan açık sayfanın adresini alır (bölümü önceden çevirmek için).
 */
public class MangaAccess extends AccessibilityService {
    static volatile MangaAccess inst;
    static volatile String lastUrl;
    private long lastUrlCheck;

    private static final String[] URL_IDS = {
        "url_bar", "location_bar_edit_text", "mozac_browser_toolbar_url_view", "url_field", "url", "search_box_text"
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
        OverlayService.onAccessChanged();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null) return;
        CharSequence pkgC = e.getPackageName();
        if (pkgC == null) return;
        String pkg = pkgC.toString();
        if (pkg.equals(getPackageName())) return;
        int t = e.getEventType();
        if (t == AccessibilityEvent.TYPE_VIEW_SCROLLED) OverlayService.onScrollHint();
        if (!isBrowser(pkg)) return;
        long now = SystemClock.uptimeMillis();
        if (t != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && now - lastUrlCheck < 1500) return;
        lastUrlCheck = now;
        String url = readUrl(pkg);
        if (url != null && !url.equals(lastUrl)) {
            lastUrl = url;
            OverlayService.onUrl(url);
        }
    }

    private static boolean isBrowser(String p) {
        p = p.toLowerCase(Locale.ROOT);
        return p.contains("chrome") || p.contains("browser") || p.contains("firefox") || p.contains("opera")
            || p.contains("brave") || p.contains("edge") || p.contains("vivaldi") || p.contains("kiwi") || p.contains("duckduckgo");
    }

    private String readUrl(String pkg) {
        AccessibilityNodeInfo root;
        try { root = getRootInActiveWindow(); } catch (Exception e) { return null; }
        if (root == null) return null;
        try {
            for (String id : URL_IDS) {
                List<AccessibilityNodeInfo> l;
                try { l = root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + id); } catch (Exception e) { continue; }
                if (l == null) continue;
                for (AccessibilityNodeInfo n : l) {
                    CharSequence tx = n.getText();
                    if (tx == null) continue;
                    String u = normalize(tx.toString());
                    if (u != null) return u;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** "manhuaplus.com/manga/x" → "https://manhuaplus.com/manga/x"; arama metinlerini eler. */
    static String normalize(String s) {
        s = s.trim();
        if (s.isEmpty() || s.contains(" ")) return null;
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            if (!s.matches("^[\\w.-]+\\.[a-zA-Z]{2,}(/.*)?$")) return null;
            s = "https://" + s;
        }
        return s;
    }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(Intent intent) {
        inst = null;
        OverlayService.onAccessChanged();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        inst = null;
        OverlayService.onAccessChanged();
        super.onDestroy();
    }

    /** Ayarlarda açık mı? (hizmet bağlanmamış olsa bile) */
    static boolean enabled(Context c) {
        if (inst != null) return true;
        try {
            String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return s != null && s.contains(c.getPackageName() + "/");
        } catch (Exception e) { return false; }
    }
}
