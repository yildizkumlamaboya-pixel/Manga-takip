package com.yildiz.mangatakip;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Uygulama içi okuyucu: bölümü sitenin kendi sayfası olarak gösterir.
 * Üst şeritte listeye dönüş ve önceki/sonraki bölüm düğmeleri vardır.
 * Açılan bölüm okundu sayılır (kaldığın yer sadece ileri gider).
 */
public class ReaderActivity extends Activity {

    static final String EXTRA_SERIES = "series";
    static final String EXTRA_TITLE = "title";
    static final String EXTRA_CHAPTERS = "chapters"; // [[num,url], ...]
    static final String EXTRA_NUM = "num";
    static final String EXTRA_PAGE = "page"; // seri sayfasını aç, bölümleri oradan al

    private WebView web;
    private WebView pre;                // sıradaki bölümün arkada önden yüklendiği sayfa
    private String preUrl = null;
    private boolean preReady = false;
    private FrameLayout root;
    private TextView label;
    private Button prevBtn, nextBtn;
    private LinearLayout header;        // üst şerit + önceki/sonraki
    private View warmView, dimView;     // gece filtresi ve karartma katmanları
    private Button endFab, scrollFab;   // bölüm sonu ve otomatik kaydırma düğmeleri
    private ScrollView panel;           // Görünüm menüsü
    private boolean headerHidden = false;
    private boolean autoScroll = false; // otomatik kaydırma açık mı (duraklatılmış olabilir)
    private boolean scrolling = false;  // şu an akıyor mu
    private float scrollAcc = 0;
    private SharedPreferences rp;       // okuyucu ayarları
    private String seriesUrl, seriesTitle, seriesPath, host;
    private final List<double[]> nums = new ArrayList<>(); // artan sırada [num]
    private final List<String> urls = new ArrayList<>();
    private double current = -1;
    private boolean pageMode = false, harvested = false;
    private boolean offlineShown = false; // şu an çevrimdışı kopya gösteriliyor
    // "Çevir" düğmesi: bölümü indirip Türkçeye çevirir, çevrilen sayfalar yerinde değişir
    private Button trBtn, aiBtn;
    private boolean aiMode = false;
    private double trNum = -1;
    private final java.util.Set<String> trSwapped = new java.util.HashSet<>();
    private final android.os.Handler trH = new android.os.Handler(android.os.Looper.getMainLooper());
    private int restoreY = -1;          // yenilemeden sonra inilecek yer (piksel)
    private double restoreRatio = -1;   // sayfa boyu değişirse oranla
    private long noSaveUntil = 0;       // sayfa yüklenip kaldığın yere inene kadar konum kaydedilmez
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable saver = new Runnable() {
        @Override public void run() {
            savePos(current);
            handler.postDelayed(this, 4000);
        }
    };

    /** Yüklenemeyen resimleri yerinde tekrar dener; yeniden denenen resim sayısını döndürür. */
    private static final String FIX_JS =
        "(function(){var n=0;document.querySelectorAll('img').forEach(function(i){"
        + "if(i.complete&&i.naturalWidth===0&&(i.currentSrc||i.src)){var s=i.currentSrc||i.src;"
        + "i.removeAttribute('src');setTimeout(function(){i.src=s;},60);n++;}});return n;})()";

    /** Her sayfada: resim yüklenemezse 1,5 sn sonra kendiliğinden 2 kez daha dener. */
    private static final String AUTO_JS =
        "(function(){if(window.__mtRetry)return;window.__mtRetry=1;"
        + "function retry(i){var k=+(i.dataset.mtTry||0);if(k>=2)return;i.dataset.mtTry=k+1;"
        + "var s=i.currentSrc||i.src;if(!s)return;setTimeout(function(){i.removeAttribute('src');"
        + "setTimeout(function(){i.src=s;},60);},1500);}"
        + "document.addEventListener('error',function(e){if(e.target&&e.target.tagName==='IMG')retry(e.target);},true);"
        + "document.querySelectorAll('img').forEach(function(i){if(i.complete&&i.naturalWidth===0)retry(i);});})()";

    /** Seri sayfasını okuyucuda açar; sayfa yüklenince bölüm listesi oradan alınır. */
    static Intent pageIntent(Context ctx, String seriesUrl, String title) {
        Intent i = intent(ctx, seriesUrl, title, "[]", -1);
        i.putExtra(EXTRA_PAGE, true);
        return i;
    }

    /** Okuyucuyu açan Intent. */
    static Intent intent(Context ctx, String seriesUrl, String title, String chaptersJson, double num) {
        Intent i = new Intent(ctx, ReaderActivity.class);
        i.putExtra(EXTRA_SERIES, seriesUrl);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_CHAPTERS, chaptersJson);
        i.putExtra(EXTRA_NUM, num);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int bg = Color.parseColor("#14121a");
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

        Intent in = getIntent();
        seriesUrl = in.getStringExtra(EXTRA_SERIES);
        seriesTitle = in.getStringExtra(EXTRA_TITLE);
        seriesPath = Parser.seriesPath(seriesUrl);
        try { host = new URL(seriesUrl).getHost(); } catch (Exception e) { host = ""; }
        loadChapters(in.getStringExtra(EXTRA_CHAPTERS));

        rp = getSharedPreferences(Checker.PREFS, MODE_PRIVATE);
        Net.applyWebView(this); // gömülü güvenli DNS

        // Katmanlar: sayfa, filtreler, üst şerit (sayfanın üstünde durur), yüzen düğmeler, menü
        root = new FrameLayout(this);
        root.setBackgroundColor(bg);

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(Color.parseColor("#1f1c28"));
        header.setElevation(dp(4));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int p = dp(4);
        bar.setPadding(p, p, p, p);

        Button back = barButton("← Liste");
        back.setOnClickListener(v -> close());
        bar.addView(back);

        label = new TextView(this);
        label.setTextColor(Color.parseColor("#f1eef6"));
        label.setTextSize(14);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(dp(6), 0, dp(6), 0);
        bar.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        trBtn = barButton("Çevir");
        trBtn.setTextSize(14);
        trBtn.setTypeface(Typeface.DEFAULT_BOLD);
        trBtn.setTextColor(Color.parseColor("#b9a4ff"));
        trBtn.setOnClickListener(v -> translateNow());
        trBtn.setOnLongClickListener(v -> { redoTranslation(); return true; });
        bar.addView(trBtn);
        // Google ile çevrilmiş bölümde: yapay zekâ (Gemini) ile yeniden çevir
        aiBtn = barButton("AI");
        aiBtn.setTextSize(14);
        aiBtn.setTypeface(Typeface.DEFAULT_BOLD);
        aiBtn.setTextColor(Color.parseColor("#ffd54a"));
        aiBtn.setVisibility(View.GONE);
        aiBtn.setOnClickListener(v -> aiTranslate());
        bar.addView(aiBtn);

        Button refresh = barButton("↻");
        refresh.setTextSize(20);
        refresh.setOnClickListener(v -> refresh());
        bar.addView(refresh);

        Button look = barButton("Aa");
        look.setTextSize(17);
        look.setTypeface(Typeface.DEFAULT_BOLD);
        look.setOnClickListener(v -> togglePanel());
        bar.addView(look);
        header.addView(bar);

        // Önceki / sonraki bölüm: büyük düğmeler
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(dp(8), 0, dp(8), dp(8));
        prevBtn = navButton("‹  Önceki", false);
        prevBtn.setOnClickListener(v -> step(-1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.setMargins(0, 0, dp(4), 0);
        nav.addView(prevBtn, lp);
        nextBtn = navButton("Sonraki  ›", true);
        nextBtn.setOnClickListener(v -> step(1));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        rlp.setMargins(dp(4), 0, 0, 0);
        nav.addView(nextBtn, rlp);
        header.addView(nav);

        // Arkada (görünmez) sıradaki bölüm, önde okunan bölüm
        pre = makeWeb(bg);
        if (android.os.Build.VERSION.SDK_INT >= 26) pre.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true);
        root.addView(pre, new FrameLayout.LayoutParams(-1, -1));
        web = makeWeb(bg);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));

        warmView = overlay(Color.rgb(255, 147, 41));
        dimView = overlay(Color.BLACK);
        root.addView(warmView, new FrameLayout.LayoutParams(-1, -1));
        root.addView(dimView, new FrameLayout.LayoutParams(-1, -1));

        root.addView(header, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        endFab = fab("Sonraki bölüm  ›", true);
        endFab.setOnClickListener(v -> step(1));
        FrameLayout.LayoutParams ep = new FrameLayout.LayoutParams(-2, dp(52), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        ep.bottomMargin = dp(24);
        root.addView(endFab, ep);

        scrollFab = fab("❚❚", false);
        scrollFab.setOnClickListener(v -> { if (scrolling) pauseScroll(); else resumeScroll(); });
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM | Gravity.END);
        sp.bottomMargin = dp(24);
        sp.rightMargin = dp(16);
        root.addView(scrollFab, sp);

        panel = buildPanel();
        root.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        setContentView(root);
        applyLook();

        pageMode = in.getBooleanExtra(EXTRA_PAGE, false);
        if (pageMode && web != null) SiteData.installCapture(web);
        if (pageMode) openSeriesPage();
        else open(in.getDoubleExtra(EXTRA_NUM, -1));
    }

    /* ---------- Seri sayfasından bölümleri alma ---------- */

    private void openSeriesPage() {
        label.setText((seriesTitle == null ? "" : seriesTitle + " · ") + "seri sayfası");
        prevBtn.setEnabled(false);
        prevBtn.setAlpha(0.35f);
        nextBtn.setEnabled(false);
        nextBtn.setAlpha(0.35f);
        noSaveUntil = Long.MAX_VALUE;
        Toast.makeText(this, "Sayfa açılınca bölümleri alacağım…", Toast.LENGTH_SHORT).show();
        web.loadUrl(seriesUrl);
    }

    private int harvestLast = -1;
    private final Object harvestToken = new Object();

    /**
     * Seri sayfası açıkken HTML'i aralıklarla okur; bölüm sayısı artmayı bırakınca
     * (liste sonradan yükleniyor olabilir) bölümleri kaydeder.
     */
    private void harvest(int attempt) {
        if (harvested || isFinishing()) return;
        String cur = web.getUrl();
        String curPath = "";
        try { curPath = new URL(cur).getPath().replaceAll("/+$", ""); } catch (Exception ignored) { }
        if (!curPath.equals(seriesPath)) return; // kullanıcı başka sayfaya geçti
        if (SiteApi.supports(seriesUrl)) {
            // Bu site bölümleri sayfaya değil API'sine koyuyor: sayfa açılınca (oturum çerezleriyle) API'den al
            if (web.getProgress() < 100 && attempt < 20) {
                handler.postAtTime(() -> harvest(attempt + 1), harvestToken, android.os.SystemClock.uptimeMillis() + 1000);
                return;
            }
            harvestNow("");
            return;
        }
        web.evaluateJavascript("document.documentElement?document.documentElement.outerHTML:''", v -> {
            String html;
            try { html = new JSONArray("[" + v + "]").getString(0); } catch (Exception e) { html = ""; }
            int count = html.isEmpty() ? 0 : Parser.parseSeriesPage(html, seriesUrl).chapters.size();
            boolean stable = count > 0 && count == harvestLast && web.getProgress() == 100;
            harvestLast = count;
            if (!stable && count == 0 && attempt >= 8 && web.getProgress() == 100) {
                harvestLast = -2;
                harvestNow(html); // bağlantı yok: sitenin verisinden bulmayı dene
                return;
            }
            if (!stable) {
                web.evaluateJavascript(SiteData.MORE_JS, null);
                if (attempt < 30) handler.postAtTime(() -> harvest(attempt + 1), harvestToken, android.os.SystemClock.uptimeMillis() + 1500);
                else if (count > 0) { harvestLast = -2; harvestNow(html); }
                else Toast.makeText(this, "Bu sayfada bölüm listesi bulunamadı", Toast.LENGTH_LONG).show();
                return;
            }
            harvestNow(html);
        });
    }

    private void harvestNow(String html) {
        harvested = true;
        web.evaluateJavascript(SiteData.COLLECT_JS, v -> harvestWith(html, SiteData.parseCollected(v)));
    }

    private void harvestWith(String html, SiteData.Collected col) {
        {
            final String page = html;
            final Context ctx = getApplicationContext();
            new Thread(() -> {
                int n;
                String err = null;
                Parser.Series got = new Parser.Series();
                try {
                    got = SiteApi.supports(seriesUrl) ? SiteApi.series(ctx, seriesUrl) : Parser.parseSeriesPage(page, seriesUrl);
                    // Sayfadaki bağlantılar eksik olabilir (sayfalı liste, sonradan yüklenen bölümler): veriden tamamla
                    try {
                        got.chapters = SiteData.fromCollected(ctx, seriesUrl, col, got.chapters);
                    } catch (Exception ignored) { }
                    n = new Checker(ctx).saveSeries(seriesUrl, got);
                } catch (Exception e) { n = -1; err = e.getMessage(); }
                final int count = n;
                final String error = err;
                final Parser.Series ps = got;
                runOnUiThread(() -> {
                    if (count > 0) {
                        nums.clear();
                        urls.clear();
                        List<Parser.Chapter> cs = new ArrayList<>(ps.chapters);
                        cs.sort((a, b) -> Double.compare(a.num, b.num));
                        for (Parser.Chapter c : cs) { nums.add(new double[]{c.num}); urls.add(c.url); }
                        Toast.makeText(this, count + " bölüm bulundu, listene eklendi. Bir bölüme dokunarak okumaya başlayabilirsin.", Toast.LENGTH_LONG).show();
                    } else if (count == 0) {
                        Toast.makeText(this, "Bu sayfada bölüm bulunamadı", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, "Kaydedilemedi: " + error, Toast.LENGTH_LONG).show();
                    }
                });
            }).start();
        }
    }

    private Button barButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#f1eef6"));
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setMinWidth(dp(44));
        b.setMinimumWidth(dp(44));
        return b;
    }

    private Button navButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor(primary ? "#ff6b4a" : "#2a2635"));
        b.setBackground(bg);
        b.setTextColor(Color.parseColor(primary ? "#1a0d08" : "#f1eef6"));
        b.setStateListAnimator(null);
        return b;
    }

    private WebView makeWeb(int bg) {
        WebView w = new WebView(this);
        w.setBackgroundColor(bg);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false); // açılır reklam pencereleri açılmaz
        s.setSupportMultipleWindows(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
        w.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (Offline.HOST.equals(u.getHost())) return false;
                // Sitenin kendi sayfaları okuyucuda kalır; reklam yönlendirmeleri engellenir
                if (u.getHost() != null && u.getHost().endsWith(host.replaceFirst("^www\\.", ""))) return false;
                // Kilitli bölümler için giriş (Discord, Google vb. ile oturum açma) okuyucuda yapılabilsin
                if (isLoginUrl(u)) return false;
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail d) {
                // Tarayıcı bileşeni çöktü: o sayfayı yenisiyle değiştir (beyaz ekranda kalmasın)
                handler.post(() -> replaceWeb(view));
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                if (Offline.HOST.equals(req.getUrl().getHost())) {
                    WebResourceResponse r = Offline.serve(getApplicationContext(), req.getUrl());
                    return r != null ? r : empty();
                }
                if (adsBlocked() && isAdHost(req.getUrl().getHost())) return adStub(req.getUrl());
                return null;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (pageMode && view == web) view.evaluateJavascript(SiteData.CAPTURE_JS, null);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                addTopSpace(view);
                if (adsBlocked()) { view.evaluateJavascript(AD_CSS_JS, null); view.evaluateJavascript(AD_CLEAN_JS, null); }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if ("about:blank".equals(url)) return;
                addTopSpace(view);
                view.evaluateJavascript(AUTO_JS, null);
                if (adsBlocked()) { view.evaluateJavascript(AD_CSS_JS, null); view.evaluateJavascript(AD_CLEAN_JS, null); }
                if (view != web) { onPreloaded(view); return; } // arkadaki önden yükleme
                offlineShown = url.startsWith("https://" + Offline.HOST) || url.startsWith("file:");
                if (pageMode && !harvested) {
                    handler.removeCallbacksAndMessages(harvestToken);
                    harvestLast = -1;
                    harvest(0);
                }
                if (restoreY >= 0) restoreScroll();
                else noSaveUntil = System.currentTimeMillis() + 1500;
                onChapterShown(url);
            }
        });
        w.setOnScrollChangeListener((v, x, y, ox, oy) -> { if (v == web) onPageScroll(y, y - oy); });
        GestureDetector taps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                // Tam ekranda dokununca düğmeler gelir/gider
                if (rp.getBoolean("r_full", true)) setHeaderHidden(!headerHidden);
                return false;
            }
        });
        w.setOnTouchListener((v, e) -> {
            if (v != web) return true;
            if (e.getAction() == MotionEvent.ACTION_DOWN && scrolling) pauseScroll();
            taps.onTouchEvent(e);
            return false;
        });
        return w;
    }

    /* ---------- Reklam engelleyici ---------- */
    // Bilinen reklam/açılır pencere ağlarına giden istekler boş yanıtla kesilir.
    // Sitenin kendi adresi ve Cloudflare doğrulaması asla engellenmez (site güvenliğine takılmamak için).
    private static final String[] AD_HOSTS = {
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "googletagservices.com", "pagead2.googlesyndication.com", "amazon-adsystem.com", "adnxs.com",
        "criteo.com", "criteo.net", "pubmatic.com", "rubiconproject.com", "openx.net", "taboola.com",
        "outbrain.com", "mgid.com", "popads.net", "popcash.net", "propellerads.com", "propellerclick.com",
        "onclickads.net", "onclkds.com", "adsterra.com", "highperformanceformat.com",
        "profitabledisplaynetwork.com", "effectivegatecpm.com", "exoclick.com", "exosrv.com",
        "realsrv.com", "tsyndicate.com", "juicyads.com", "trafficjunky.net", "clickadu.com",
        "hilltopads.net", "a-ads.com", "adcash.com", "ad-maven.com", "admaven.com", "monetag.com",
        "adfox.ru", "an.yandex.ru", "yandexadexchange.net", "adskeeper.com", "adskeeper.co.uk",
        "bidvertiser.com", "revcontent.com", "zedo.com", "smartadserver.com", "adform.net",
        "yieldmo.com", "media.net", "infolinks.com", "chitika.com", "vidoomy.com", "ezoic.net",
        "adsco.re", "fundingchoicesmessages.google.com", "googleads.g.doubleclick.net", "tpc.googlesyndication.com", "ep1.adtrafficquality.google", "ep2.adtrafficquality.google", "ad.plus", "adtelligent.com", "betweendigital.com", "admatic.com.tr",
        "reklamstore.com", "reklamaction.com", "tr.adserver", "adgager.com",
        "acscdn.com", "aclib.net", "adtng.com", "pemsrv.com", "onclicka.com", "onclickalgo.com", "bidgear.com",
        "galaksion.com", "richads.com", "rtmark.net", "propu.sh", "pubfuture-ad.com", "pubfuture.com",
        "adpushup.com", "push-sdk.com", "pushame.com", "clickunder.ru", "admitad.com", "adsco.re",
        "dolohen.com", "whos.amung.us", "histats.com", "popmyads.com", "poptival.com", "popunder.net",
        "adxpremium.services", "notifpush.com", "pushwhy.com", "displayvertising.com", "wpadmngr.com",
        "landingtrk.com", "trafficstars.com", "tsyndicate.com", "magsrv.com", "a.magsrv.com"
    };

    /** Reklam kutularını gizleyen stil (sitenin kendi reklam alanları). */
    private static final String AD_CSS_JS =
        "(function(){if(document.getElementById('__mtAds'))return;var s=document.createElement('style');s.id='__mtAds';"
        + "s.textContent='ins.adsbygoogle,[id^=div-gpt-ad],[id*=google_ads],iframe[src*=doubleclick],"
        + "iframe[src*=googlesyndication],iframe[src*=\"/ads\"],.ad-container,.ads-container,.advert,.advertisement,"
        + ".reklam,.reklamlar,[class*=reklam-],[id*=reklam],.ads-banner,.banner-ads,.ad-banner,.sticky-ads,"
        + ".popup-ads{display:none!important;visibility:hidden!important;height:0!important}';"
        + "(document.head||document.documentElement).appendChild(s);})()";

    /**
     * Ekranı kaplayan reklam pencerelerini temizler: sayfaya sonradan eklenen sabit (fixed) katmanlar
     * "indir / kazandın / bahis" gibi yazı ya da başka siteden çerçeve içeriyorsa, ya da sayfayı karartan
     * boş perde ise gizlenir. Okunan manga resimleri ve sitenin kendi menüleri dokunulmaz.
     */
    private static final String AD_CLEAN_JS =
        "(function(){if(window.__mtClean)return;window.__mtClean=1;"
        + "var bad=/(dosyay\\u0131 indir|dosyayi indir|indirme haz\\u0131r|indirme hazir|indir\\b|download|kazand\\u0131n|tebrikler|bahis|casino|bonus|\\u00f6d\\u00fcl|hemen t\\u0131kla|virus|vir\\u00fcs|g\\u00fcncelle)/i;"
        + "var AD='ins.adsbygoogle,.adsbygoogle-noablate,[data-vignette-loaded],[id*=google_vignette],iframe[id^=aswift],iframe[name^=aswift],iframe[id^=google_ads],iframe[src*=googleads],iframe[src*=doubleclick],iframe[src*=googlesyndication]';"
        + "var wall=/(ad ?-?block|ads? blocker|adblocker|block ads|disabling these ad|disable (your |the |these )?ad|whitelist|reklam engel|beyaz listeye)/i;"
        + "function hide(e){e.style.setProperty('display','none','important');e.style.setProperty('visibility','hidden','important');e.__mtHid=1;}"
        + "function manga(e){return !!e.querySelector('img[src*=chapter],img[data-src],img[src*=uploads],img[src*=manga]');}"
        + "function check(e){if(!e||e.__mtHid||e.tagName==='SCRIPT'||e.tagName==='STYLE'||e.tagName==='LINK')return false;var cs=getComputedStyle(e);"
        + "if(cs.position!=='fixed'&&cs.position!=='sticky')return false;if(cs.display==='none')return false;var z=parseInt(cs.zIndex)||0;var r=e.getBoundingClientRect();"
        + "if(r.width<40||r.height<30)return false;var raw=(e.innerText||'').slice(0,500).replace(/\\u0130/g,'i');var txt=raw.toLowerCase()+' '+raw.replace(/I/g,'\\u0131').toLowerCase();"
        + "var area=r.width*r.height/(innerWidth*innerHeight);var ifr=e.tagName==='IFRAME'||!!e.querySelector('iframe');var m=manga(e);"
        + "if(wall.test(txt)&&area>0.02){hide(e);window.__mtWall=1;return true;}var hit=(bad.test(txt)&&(z>=10||area>0.15))||(ifr&&!m&&(z>=10||area>0.25))||(area>0.5&&z>=100&&raw.trim().length<40&&!m&&!e.querySelector('img'));"
        + "if(hit){hide(e);return true;}return false;}"
        + "function walk(n,d){var hid=false;for(var i=0;i<n.children.length&&i<60;i++){var k=n.children[i];if(check(k))hid=true;else if(d<4&&k.children.length)hid=walk(k,d+1)||hid;}return hid;}"
        + "function clean(){if(!document.body)return;var hid=false;var a=document.querySelectorAll(AD);for(var i=0;i<a.length;i++){if(!manga(a[i])){hide(a[i]);hid=true;}}"
        + "if(walk(document.body,0))hid=true;"
        + "if(location.hash.indexOf('google_vignette')>=0){history.replaceState(null,'',location.href.split('#')[0]);hid=true;}"
        + "if(hid){document.documentElement.style.overflow='';document.body.style.overflow='';document.body.style.position='';document.documentElement.style.position='';}if(window.__mtWall){[document.documentElement,document.body].forEach(function(x){x.style.setProperty('overflow','auto','important');x.style.setProperty('overflow-y','auto','important');if(getComputedStyle(x).position==='fixed')x.style.setProperty('position','static','important');x.style.removeProperty('filter');x.style.setProperty('pointer-events','auto','important');});}}"
        + "clean();setInterval(clean,700);var t=0;try{new MutationObserver(function(){if(t)return;t=setTimeout(function(){t=0;clean();},60);}).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class']});}catch(x){}"
        + "addEventListener('hashchange',clean);})()";

    private boolean adsBlocked() { return rp == null || rp.getBoolean("r_ads", true); }

    private boolean isAdHost(String h) {
        if (h == null) return false;
        h = h.toLowerCase(java.util.Locale.ROOT);
        String site = host.replaceFirst("^www\\.", "");
        if (h.endsWith(site) || h.endsWith("cloudflare.com") || h.endsWith("cloudflareinsights.com")) return false;
        for (String a : AD_HOSTS) if (h.equals(a) || h.endsWith("." + a)) return true;
        return false;
    }

    /** Reklam betiği yerine zararsız boş taklit: reklam gelmez ama site "reklam engelleyici var" uyarısı göstermez. */
    private static final String AD_STUB =
        "window.adsbygoogle=window.adsbygoogle||[];try{window.adsbygoogle.loaded=true;window.adsbygoogle.push=function(){};}catch(e){}"
        + "window.googletag=window.googletag||{cmd:[]};";

    private static WebResourceResponse adStub(Uri u) {
        String p = u.getPath() == null ? "" : u.getPath().toLowerCase(java.util.Locale.ROOT);
        boolean js = p.endsWith(".js") || p.contains("/js/") || p.contains("gpt") || p.contains("adsbygoogle");
        java.util.Map<String, String> h = new java.util.HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "no-store");
        byte[] body = js ? AD_STUB.getBytes(java.nio.charset.StandardCharsets.UTF_8) : new byte[0];
        return new WebResourceResponse(js ? "application/javascript" : "text/plain", "utf-8", 200, "OK", h,
            new java.io.ByteArrayInputStream(body));
    }

    private static WebResourceResponse empty() {
        return new WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
    }

    /** Çöken sayfayı yenisiyle değiştirir; okunan sayfaysa bölümü yeniden açar. */
    private void replaceWeb(WebView dead) {
        int bg = Color.parseColor("#14121a");
        int idx = root.indexOfChild(dead);
        if (idx < 0) return;
        boolean wasFront = dead == web;
        root.removeView(dead);
        try { dead.destroy(); } catch (Exception ignored) { }
        WebView fresh = makeWeb(bg);
        root.addView(fresh, idx, new FrameLayout.LayoutParams(-1, -1));
        if (wasFront) {
            web = fresh;
            if (android.os.Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
            Toast.makeText(this, "Sayfa yeniden yükleniyor…", Toast.LENGTH_SHORT).show();
            if (pageMode) web.loadUrl(seriesUrl); else open(current);
        } else {
            pre = fresh;
            preUrl = null;
            preReady = false;
        }
    }

    /* ---------- Sıradaki bölümü önden yükleme ---------- */

    /** Arkadaki sayfayı baştan sona kaydırıp resimlerin yüklenmesini sağlar, sonra başa döner. */
    private static final String PRE_JS =
        "(function(){if(window.__mtPre)return;var y=0;window.__mtPre=setInterval(function(){"
        + "document.querySelectorAll('img[loading=lazy]').forEach(function(i){i.loading='eager';});"
        + "y+=innerHeight;scrollTo(0,y);if(y>document.documentElement.scrollHeight+innerHeight){"
        + "clearInterval(window.__mtPre);window.__mtPre=-1;scrollTo(0,0);}},400);})()";

    private final Runnable preloadNext = this::startPreload;

    private void schedulePreload() {
        handler.removeCallbacks(preloadNext);
        if (pageMode || !rp.getBoolean("r_pre", true)) {
            if (preUrl != null) { preUrl = null; preReady = false; pre.stopLoading(); pre.loadUrl("about:blank"); }
            return;
        }
        handler.postDelayed(preloadNext, 800); // okunan bölüm açılır açılmaz sıradaki hazırlanır
    }

    private void startPreload() {
        int i = indexOf(current);
        if (i < 0 || i >= nums.size() - 1) return;
        String next = urls.get(i + 1);
        if (next.equals(preUrl) || Offline.has(this, seriesUrl, nums.get(i + 1)[0])) return;
        preUrl = next;
        preReady = false;
        pre.stopLoading();
        pre.loadUrl(next);
    }

    private void onPreloaded(WebView v) {
        if (preUrl == null) return;
        preReady = true;
        v.evaluateJavascript(PRE_JS, null);
    }

    /** Önden yüklenen sayfayı öne alır (Sonraki'ye basınca anında açılır). */
    private void showPreloaded(double num) {
        WebView old = web;
        web = pre;
        pre = old;
        root.removeView(old);
        root.addView(old, 0, new FrameLayout.LayoutParams(-1, -1));
        boolean ready = preReady;
        preUrl = null;
        preReady = false;
        pre.stopLoading();
        pre.loadUrl("about:blank");

        current = num;
        offlineShown = false;
        stopAutoScroll();
        endFab.setVisibility(View.GONE);
        setHeaderHidden(false);
        web.evaluateJavascript("if(window.__mtPre>0)clearInterval(window.__mtPre);window.__mtPre=-1;scrollTo(0,0)", null);
        web.scrollTo(0, 0);
        loadSavedPos(num);
        if (ready) {
            if (restoreY >= 0) restoreScroll();
            else noSaveUntil = System.currentTimeMillis() + 1500;
        }
        updateBar();
        markRead(current);
        schedulePreload();
        ensureOffline();
    }

    /** Bu manga için çevrimdışı açıksa kaldığın yerden sonraki bölümleri arka planda indir. */
    private void ensureOffline() {
        if (current < 0) return;
        if (Offline.wanted(this, seriesUrl) <= 0) { Offline.markReadUpTo(this, seriesUrl, current); return; }
        JSONArray arr = new JSONArray();
        for (int k = 0; k < nums.size(); k++) {
            JSONArray c = new JSONArray();
            try { c.put(nums.get(k)[0]); } catch (Exception ignored) { }
            c.put(urls.get(k));
            arr.put(c);
        }
        Offline.ensure(this, seriesUrl, arr, current);
    }

    private View overlay(int color) {
        View v = new View(this);
        v.setBackgroundColor(color);
        v.setAlpha(0f);
        v.setClickable(false);
        v.setFocusable(false);
        return v;
    }

    private Button fab(String text, boolean primary) {
        Button b = navButton(text, primary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(28));
        bg.setColor(Color.parseColor(primary ? "#ff6b4a" : "#2a2635"));
        b.setBackground(bg);
        b.setElevation(dp(6));
        b.setPadding(dp(22), 0, dp(22), 0);
        b.setVisibility(View.GONE);
        return b;
    }

    /* ---------- Görünüm ayarları ---------- */

    /** Kaydedilmiş ayarları ekrana uygular. */
    private void applyLook() {
        warmView.setAlpha(rp.getInt("r_warm", 0) / 100f * 0.45f);
        dimView.setAlpha(rp.getInt("r_dim", 0) / 100f * 0.7f);
        WindowManager.LayoutParams w = getWindow().getAttributes();
        w.screenBrightness = rp.getBoolean("r_brightSys", true) ? -1f : Math.max(0.01f, rp.getInt("r_bright", 50) / 100f);
        getWindow().setAttributes(w);
        if (rp.getBoolean("r_awake", true)) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!rp.getBoolean("r_full", true)) setHeaderHidden(false);
        scheduleBreak();
    }

    private TextView panelText(String t, int size, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextSize(size);
        tv.setTextColor(Color.parseColor(bold ? "#f1eef6" : "#a9a3b8"));
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private void tint(SeekBar sb) {
        ColorStateList c = ColorStateList.valueOf(Color.parseColor("#ff6b4a"));
        sb.setProgressTintList(c);
        sb.setThumbTintList(c);
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#4a4458")));
    }

    private interface IntSink { void set(int v); }

    private void addSlider(LinearLayout box, String title, String key, int def, int max, IntSink onChange) {
        box.addView(panelText(title, 14, true), new LinearLayout.LayoutParams(-1, -2));
        SeekBar sb = new SeekBar(this);
        sb.setMax(max);
        sb.setProgress(rp.getInt(key, def));
        tint(sb);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                if (!user) return;
                rp.edit().putInt(key, v).apply();
                onChange.set(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(40));
        lp.bottomMargin = dp(6);
        box.addView(sb, lp);
    }

    private CheckBox addCheck(LinearLayout box, String title, String key, boolean def, Runnable after) {
        CheckBox cb = new CheckBox(this);
        cb.setText(title);
        cb.setTextSize(15);
        cb.setTextColor(Color.parseColor("#f1eef6"));
        cb.setButtonTintList(ColorStateList.valueOf(Color.parseColor("#ff6b4a")));
        cb.setChecked(rp.getBoolean(key, def));
        cb.setOnCheckedChangeListener((v, on) -> { rp.edit().putBoolean(key, on).apply(); if (after != null) after.run(); });
        box.addView(cb, new LinearLayout.LayoutParams(-1, dp(44)));
        return cb;
    }

    private static final int[] BREAKS = {0, 20, 30, 45, 60};

    private String breakLabel() {
        int m = rp.getInt("r_break", 0);
        return m == 0 ? "Mola hatırlatıcı: Kapalı" : "Mola hatırlatıcı: " + m + " dakikada bir";
    }

    private ScrollView buildPanel() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#1f1c28"));
        float r = dp(20);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sv.setBackground(bg);
        sv.setElevation(dp(12));
        sv.setClickable(true); // alttaki sayfaya dokunuş geçmesin

        TextView title = panelText("Görünüm", 18, true);
        title.setPadding(0, 0, 0, dp(10));
        box.addView(title);

        addSlider(box, "Gece filtresi (sıcak renk)", "r_warm", 0, 100, v -> applyLook());
        addSlider(box, "Karartma", "r_dim", 0, 100, v -> applyLook());

        box.addView(panelText("Parlaklık", 14, true));
        SeekBar bright = new SeekBar(this);
        bright.setMax(100);
        bright.setProgress(rp.getInt("r_bright", 50));
        tint(bright);
        CheckBox sys = new CheckBox(this);
        bright.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                if (!user) return;
                rp.edit().putInt("r_bright", v).putBoolean("r_brightSys", false).apply();
                sys.setChecked(false);
                applyLook();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        box.addView(bright, new LinearLayout.LayoutParams(-1, dp(40)));
        sys.setText("Telefonun parlaklığını kullan");
        sys.setTextSize(15);
        sys.setTextColor(Color.parseColor("#f1eef6"));
        sys.setButtonTintList(ColorStateList.valueOf(Color.parseColor("#ff6b4a")));
        sys.setChecked(rp.getBoolean("r_brightSys", true));
        sys.setOnCheckedChangeListener((v, on) -> { rp.edit().putBoolean("r_brightSys", on).apply(); applyLook(); });
        box.addView(sys, new LinearLayout.LayoutParams(-1, dp(44)));

        View line = new View(this);
        line.setBackgroundColor(Color.parseColor("#2f2a3b"));
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(-1, dp(1));
        ll.setMargins(0, dp(8), 0, dp(8));
        box.addView(line, ll);

        addSlider(box, "Otomatik kaydırma hızı", "r_speed", 3, 9, v -> { });
        Button auto = navButton(autoScroll ? "Otomatik kaydırmayı durdur" : "Otomatik kaydırmayı başlat", false);
        auto.setTextSize(15);
        auto.setOnClickListener(v -> {
            if (autoScroll) stopAutoScroll(); else { startAutoScroll(); togglePanel(); }
            auto.setText(autoScroll ? "Otomatik kaydırmayı durdur" : "Otomatik kaydırmayı başlat");
        });
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-1, dp(46));
        ap.bottomMargin = dp(8);
        box.addView(auto, ap);

        addCheck(box, "Tam ekran (kaydırınca düğmeleri gizle)", "r_full", true, this::applyLook);
        addCheck(box, "Okurken ekran kararmasın", "r_awake", true, this::applyLook);
        addCheck(box, "Ses tuşlarıyla sayfa kaydır", "r_vol", false, null);
        addCheck(box, "Sıradaki bölümü önden yükle", "r_pre", true, this::schedulePreload);
        addCheck(box, "Reklamları engelle", "r_ads", true, () -> web.reload());

        Button brk = navButton(breakLabel(), false);
        brk.setTextSize(15);
        brk.setOnClickListener(v -> {
            int m = rp.getInt("r_break", 0), i = 0;
            for (int k = 0; k < BREAKS.length; k++) if (BREAKS[k] == m) i = k;
            rp.edit().putInt("r_break", BREAKS[(i + 1) % BREAKS.length]).apply();
            brk.setText(breakLabel());
            scheduleBreak();
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, dp(46));
        bp.topMargin = dp(4);
        box.addView(brk, bp);

        // Arka plan müziği
        View line2 = new View(this);
        line2.setBackgroundColor(Color.parseColor("#2f2a3b"));
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(-1, dp(1));
        l2.setMargins(0, dp(10), 0, dp(8));
        box.addView(line2, l2);
        box.addView(panelText("Arka plan müziği", 14, true));
        addCheck(box, "Okurken müzik çal", Music.ON, false, () -> {
            applyMusic();
        });
        musicSrcBtn = navButton(musicLabel(), false);
        musicSrcBtn.setTextSize(14);
        musicSrcBtn.setOnClickListener(v -> chooseMusicSource());
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, dp(46));
        mp.bottomMargin = dp(6);
        box.addView(musicSrcBtn, mp);
        addSlider(box, "Müzik sesi", Music.VOL, 40, 100, v -> {
            Music.setVolume(this, v);
            if (yt != null) yt.evaluateJavascript("window.player&&player.setVolume&&player.setVolume(" + v + ")", null);
        });

        Button reset = navButton("Ayarları sıfırla", false);
        reset.setTextSize(15);
        reset.setOnClickListener(v -> resetLook());
        LinearLayout.LayoutParams zp = new LinearLayout.LayoutParams(-1, dp(46));
        zp.topMargin = dp(12);
        box.addView(reset, zp);

        Button ok = navButton("Tamam", true);
        ok.setOnClickListener(v -> togglePanel());
        LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(-1, dp(48));
        op.topMargin = dp(12);
        box.addView(ok, op);

        sv.addView(box);
        sv.setVisibility(View.GONE);
        return sv;
    }

    /* ---------- Müzik ---------- */
    private Button musicSrcBtn;
    private static final int REQ_MUSIC = 31;

    private String musicLabel() {
        String code = Music.source(this);
        String name = Music.sourceName(code);
        if ("files".equals(code)) name += " (" + Music.uris(this).size() + " parça)";
        if ("spotify".equals(code)) name = "Spotify · " + Music.spotifyName(this);
        if ("youtube".equals(code)) { String[] c = Music.ytCurrent(this); name = "YouTube · " + (c == null ? "video seçilmedi" : c[0]); }
        return "Kaynak: " + name;
    }

    private void chooseMusicSource() {
        String[] codes = Music.sourceCodes();
        String[] names = new String[codes.length];
        int checked = 0;
        for (int i = 0; i < codes.length; i++) {
            names[i] = Music.sourceName(codes[i]);
            if (codes[i].equals(Music.source(this))) checked = i;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Müzik kaynağı")
            .setSingleChoiceItems(names, checked, (d, which) -> {
                d.dismiss();
                if ("files".equals(codes[which])) { pickMusicFiles(); return; }
                if ("spotify".equals(codes[which])) { chooseSpotify(); return; }
                if ("youtube".equals(codes[which])) { chooseYouTube(); return; }
                Music.setSource(this, codes[which]);
                musicSrcBtn.setText(musicLabel());
                applyMusic();
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    /** Müziği ayara göre başlat/durdur (YouTube okuyucudaki küçük oynatıcıda çalar). */
    private void applyMusic() {
        if (Music.enabled(this)) Music.start(this); else Music.stop(this);
        updateYouTube();
    }

    /* ---------- YouTube küçük oynatıcı ---------- */
    private WebView yt;
    private LinearLayout ytBox;
    private String ytLoaded = null;

    private void updateYouTube() {
        boolean on = Music.enabled(this) && "youtube".equals(Music.source(this));
        String[] cur = on ? Music.ytCurrent(this) : null;
        if (cur == null) {
            if (ytBox != null) { ytBox.setVisibility(View.GONE); if (yt != null) yt.loadUrl("about:blank"); ytLoaded = null; }
            return;
        }
        if (ytBox == null) buildYtBox();
        ytBox.setVisibility(View.VISIBLE);
        String key = cur[1] + "|" + cur[2];
        if (key.equals(ytLoaded)) { yt.evaluateJavascript("window.player&&player.playVideo&&player.playVideo()", null); return; }
        ytLoaded = key;
        int vol = Music.prefs(this).getInt(Music.VOL, 40);
        String vid = cur[1], list = cur[2];
        String vars = "autoplay:1,playsinline:1,rel:0,modestbranding:1,origin:'https://mangatakip.app'"
            + (list.isEmpty() ? ",loop:1,playlist:'" + vid + "'" : ",listType:'playlist',list:'" + list + "',loop:1");
        String html = "<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<meta name=referrer content='strict-origin-when-cross-origin'>"
            + "<style>html,body{margin:0;background:#000;height:100%;overflow:hidden}#p{position:absolute;inset:0;width:100%;height:100%}</style>"
            + "</head><body><div id=p></div><script src='https://www.youtube.com/iframe_api'></script><script>"
            + "var player;function onYouTubeIframeAPIReady(){player=new YT.Player('p',{"
            + (vid.isEmpty() ? "" : "videoId:'" + vid + "',")
            + "playerVars:{" + vars + "},events:{onReady:function(e){e.target.setVolume(" + vol + ");e.target.playVideo();},"
            + "onError:function(e){MangaYT.error(String(e.data));}}});}</script></body></html>";
        yt.loadDataWithBaseURL("https://mangatakip.app/", html, "text/html", "utf-8", null);
    }

    private void ytPause() {
        if (yt != null) yt.evaluateJavascript("window.player&&player.pauseVideo&&player.pauseVideo()", null);
    }

    /** Sürüklenebilir küçük pencere: üstte tutma şeridi (♪ ad, ✕), altında YouTube oynatıcısı. */
    private void buildYtBox() {
        ytBox = new LinearLayout(this);
        ytBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#1f1c28"));
        bg.setCornerRadius(dp(12));
        ytBox.setBackground(bg);
        ytBox.setClipToOutline(true);
        ytBox.setElevation(dp(10));

        LinearLayout strip = new LinearLayout(this);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(dp(8), 0, dp(2), 0);
        TextView t = new TextView(this);
        t.setText("♪ müzik · sürükle");
        t.setTextColor(Color.parseColor("#a9a3b8"));
        t.setTextSize(11);
        strip.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView x = new TextView(this);
        x.setText("✕");
        x.setTextColor(Color.parseColor("#f1eef6"));
        x.setTextSize(15);
        x.setPadding(dp(10), dp(2), dp(10), dp(2));
        x.setOnClickListener(v -> {
            Music.prefs(this).edit().putBoolean(Music.ON, false).apply();
            applyMusic();
            Toast.makeText(this, "Müzik kapatıldı (Aa menüsünden açabilirsin)", Toast.LENGTH_SHORT).show();
        });
        strip.addView(x);
        ytBox.addView(strip, new LinearLayout.LayoutParams(-1, dp(26)));

        yt = new WebView(this);
        yt.setBackgroundColor(Color.BLACK);
        WebSettings s = yt.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        yt.setWebChromeClient(new android.webkit.WebChromeClient());
        yt.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                // YouTube logosuna basılırsa uygulama dışına çıkma
                return true;
            }
        });
        yt.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface public void error(String code) {
                runOnUiThread(() -> Toast.makeText(ReaderActivity.this,
                    "Bu video uygulama içinde oynatılamıyor (sahibi izin vermemiş). Başka bir video seç.", Toast.LENGTH_LONG).show());
            }
        }, "MangaYT");
        // 16:9 ve YouTube'un en küçük oynatıcı boyutundan büyük
        ytBox.addView(yt, new LinearLayout.LayoutParams(dp(192), dp(108)));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        lp.leftMargin = dp(12);
        lp.bottomMargin = dp(90);
        root.addView(ytBox, root.indexOfChild(panel), lp);

        // Şeritten tutup sürükle
        final float[] down = new float[4];
        strip.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = e.getRawX(); down[1] = e.getRawY(); down[2] = ytBox.getTranslationX(); down[3] = ytBox.getTranslationY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    ytBox.setTranslationX(down[2] + e.getRawX() - down[0]);
                    ytBox.setTranslationY(down[3] + e.getRawY() - down[1]);
                    return true;
                default:
                    return false;
            }
        });
    }

    /** Kayıtlı YouTube videoları/listeleri: birini seç ya da link ekle. */
    private void chooseYouTube() {
        JSONArray lists = Music.ytLists(this);
        String[] items = new String[lists.length() + 1];
        for (int i = 0; i < lists.length(); i++) items[i] = lists.optJSONArray(i).optString(0);
        items[lists.length()] = "＋ YouTube linki ekle (video ya da oynatma listesi)";
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("YouTube")
            .setItems(items, (d, which) -> {
                if (which == lists.length()) { addYouTube(); return; }
                Music.selectYt(this, which);
                musicSrcBtn.setText(musicLabel());
                applyMusic();
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    private void addYouTube() {
        android.widget.EditText in = new android.widget.EditText(this);
        in.setHint("https://youtu.be/…");
        in.setSingleLine(true);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("YouTube linki ekle")
            .setMessage("YouTube'da videoda Paylaş → Kopyala, sonra buraya yapıştır. Oynatma listesi linki de olur.")
            .setView(in)
            .setPositiveButton("Ekle", (d, w) -> {
                String link = in.getText().toString().trim();
                String[] ids = Music.ytParse(link);
                if (ids == null) { Toast.makeText(this, "Bu bir YouTube linki değil", Toast.LENGTH_LONG).show(); return; }
                final Context ctx = getApplicationContext();
                new Thread(() -> {
                    String name = ids[0].isEmpty() ? "YouTube listesi" : "YouTube videosu";
                    try {
                        String u = ids[0].isEmpty() ? "https://www.youtube.com/playlist?list=" + ids[1] : "https://www.youtube.com/watch?v=" + ids[0];
                        java.net.HttpURLConnection c = Net.open(ctx, "https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode(u, "UTF-8"));
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(8000);
                        if (c.getResponseCode() == 200) name = new JSONObject(Net.readAll(c.getInputStream())).optString("title", name);
                        c.disconnect();
                    } catch (Exception ignored) { }
                    JSONArray a = Music.ytLists(ctx);
                    JSONArray item = new JSONArray();
                    item.put(name);
                    item.put(ids[0]);
                    item.put(ids[1]);
                    a.put(item);
                    Music.saveYtLists(ctx, a);
                    final String n = name;
                    runOnUiThread(() -> {
                        Music.selectYt(this, a.length() - 1);
                        musicSrcBtn.setText(musicLabel());
                        Toast.makeText(this, "Eklendi: " + n, Toast.LENGTH_SHORT).show();
                        applyMusic();
                    });
                }).start();
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    /** Kayıtlı Spotify listeleri: birini seç ya da yeni link ekle. */
    private void chooseSpotify() {
        JSONArray lists = Music.spotifyLists(this);
        String[] items = new String[lists.length() + 1];
        for (int i = 0; i < lists.length(); i++) items[i] = lists.optJSONArray(i).optString(0);
        items[lists.length()] = "＋ Spotify listesi ekle (link yapıştır)";
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Spotify listesi")
            .setItems(items, (d, which) -> {
                if (which == lists.length()) { addSpotifyList(); return; }
                Music.selectSpotify(this, which);
                musicSrcBtn.setText(musicLabel());
                Toast.makeText(this, "Spotify açılacak; müzik başlayınca geri dön", Toast.LENGTH_LONG).show();
                applyMusic();
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    private void addSpotifyList() {
        android.widget.EditText in = new android.widget.EditText(this);
        in.setHint("https://open.spotify.com/playlist/…");
        in.setSingleLine(true);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Spotify listesi ekle")
            .setMessage("Spotify'da listede ⋯ → Paylaş → Bağlantıyı kopyala, sonra buraya yapıştır.")
            .setView(in)
            .setPositiveButton("Ekle", (d, w) -> {
                String link = in.getText().toString().trim();
                String id = Music.playlistId(link);
                if (id == null) { Toast.makeText(this, "Bu bir Spotify liste linki değil", Toast.LENGTH_LONG).show(); return; }
                final Context ctx = getApplicationContext();
                new Thread(() -> {
                    // Liste adını Spotify'ın herkese açık bilgisinden al
                    String name = "Spotify listesi";
                    try {
                        java.net.HttpURLConnection c = Net.open(ctx, "https://open.spotify.com/oembed?url=https://open.spotify.com/playlist/" + id);
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(8000);
                        if (c.getResponseCode() == 200) name = new JSONObject(Net.readAll(c.getInputStream())).optString("title", name);
                        c.disconnect();
                    } catch (Exception ignored) { }
                    JSONArray a = Music.spotifyLists(ctx);
                    JSONArray item = new JSONArray();
                    item.put(name);
                    item.put("https://open.spotify.com/playlist/" + id);
                    a.put(item);
                    Music.saveSpotifyLists(ctx, a);
                    final String n = name;
                    runOnUiThread(() -> {
                        Music.selectSpotify(this, a.length() - 1);
                        musicSrcBtn.setText(musicLabel());
                        Toast.makeText(this, "Eklendi: " + n, Toast.LENGTH_SHORT).show();
                        applyMusic();
                    });
                }).start();
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    private void pickMusicFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try { startActivityForResult(i, REQ_MUSIC); } catch (Exception e) {
            Toast.makeText(this, "Dosya seçici açılamadı", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_MUSIC || res != RESULT_OK || data == null) return;
        JSONArray arr = new JSONArray();
        List<Uri> picked = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int k = 0; k < data.getClipData().getItemCount(); k++) picked.add(data.getClipData().getItemAt(k).getUri());
        } else if (data.getData() != null) picked.add(data.getData());
        for (Uri u : picked) {
            try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
            arr.put(u.toString());
        }
        if (arr.length() == 0) return;
        Music.setSource(this, "files");
        Music.prefs(this).edit().putString(Music.URIS, arr.toString()).apply();
        if (musicSrcBtn != null) musicSrcBtn.setText(musicLabel());
        Toast.makeText(this, arr.length() + " parça seçildi", Toast.LENGTH_SHORT).show();
    }

    /** Görünüm menüsündeki ayarları ilk haline döndürür (filtre, karartma, parlaklık vb.). */
    private void resetLook() {
        rp.edit()
            .remove("r_warm").remove("r_dim").remove("r_bright").remove("r_brightSys")
            .remove("r_speed").remove("r_full").remove("r_awake").remove("r_vol")
            .remove("r_pre").remove("r_ads").remove("r_break")
            .apply();
        stopAutoScroll();
        applyLook();
        // Menüyü yeni değerlerle yeniden kur
        int idx = root.indexOfChild(panel);
        root.removeView(panel);
        panel = buildPanel();
        panel.setVisibility(View.VISIBLE);
        root.addView(panel, idx, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        schedulePreload();
        Toast.makeText(this, "Görünüm ayarları sıfırlandı", Toast.LENGTH_SHORT).show();
    }

    private void togglePanel() {
        boolean show = panel.getVisibility() != View.VISIBLE;
        panel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) { pauseScroll(); setHeaderHidden(false); }
    }

    /* ---------- Tam ekran ---------- */

    /** Üst şerit sayfanın üstünde durduğu için sayfanın başına o kadar boşluk eklenir. */
    private void addTopSpace(WebView w) {
        int hp = header.getHeight();
        int ww = w.getWidth();
        if (hp <= 0 || ww <= 0) { header.post(() -> addTopSpace(w)); return; }
        w.evaluateJavascript("(function(hp,ww){if(!document.body||document.getElementById('__mtTop'))return;"
            + "var d=document.createElement('div');d.id='__mtTop';d.style.height=Math.round(hp*innerWidth/ww)+'px';"
            + "document.body.insertBefore(d,document.body.firstChild);})(" + hp + "," + ww + ")", null);
    }

    private void setHeaderHidden(boolean hide) {
        if (hide == headerHidden) return;
        if (hide && panel != null && panel.getVisibility() == View.VISIBLE) return;
        headerHidden = hide;
        header.animate().translationY(hide ? -header.getHeight() : 0).setDuration(180).start();
    }

    private void onPageScroll(int y, int dy) {
        if (rp.getBoolean("r_full", true) && !scrolling) {
            if (dy > 12 && y > header.getHeight()) setHeaderHidden(true);
            else if (dy < -12) setHeaderHidden(false);
        }
        // Bölümün sonuna gelince "Sonraki bölüm" düğmesi
        int i = indexOf(current);
        boolean atEnd = !web.canScrollVertically(1) && y > 0;
        boolean hasNext = i >= 0 && i < nums.size() - 1;
        if (atEnd && hasNext) endFab.setText("Sonraki bölüm: " + Parser.fmt(nums.get(i + 1)[0]) + "  ›");
        endFab.setVisibility(atEnd && hasNext ? View.VISIBLE : View.GONE);
        if (atEnd && scrolling) stopAutoScroll();
    }

    /* ---------- Otomatik kaydırma ---------- */

    private final Runnable scrollStep = new Runnable() {
        @Override public void run() {
            if (!scrolling) return;
            // hız 1..10 → saniyede 20..200 dp
            float pxPerFrame = (rp.getInt("r_speed", 3) + 1) * 20f * getResources().getDisplayMetrics().density / 60f;
            scrollAcc += pxPerFrame;
            int dy = (int) scrollAcc;
            if (dy > 0) { web.scrollBy(0, dy); scrollAcc -= dy; }
            if (!web.canScrollVertically(1)) { stopAutoScroll(); return; }
            handler.postDelayed(this, 16);
        }
    };

    private void startAutoScroll() {
        autoScroll = true;
        scrollFab.setVisibility(View.VISIBLE);
        resumeScroll();
    }

    private void resumeScroll() {
        if (!autoScroll) return;
        scrolling = true;
        scrollFab.setText("❚❚");
        if (rp.getBoolean("r_full", true)) setHeaderHidden(true);
        handler.removeCallbacks(scrollStep);
        handler.post(scrollStep);
    }

    private void pauseScroll() {
        if (!scrolling) return;
        scrolling = false;
        handler.removeCallbacks(scrollStep);
        scrollFab.setText("▶");
    }

    private void stopAutoScroll() {
        pauseScroll();
        autoScroll = false;
        scrollFab.setVisibility(View.GONE);
    }

    /* ---------- Ses tuşları ---------- */

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if ((k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_UP) && rp.getBoolean("r_vol", false)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                int dir = k == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1;
                web.evaluateJavascript("scrollBy({top:" + dir + "*innerHeight*0.8,behavior:'smooth'})", null);
            }
            return true; // ses değişmesin
        }
        return super.dispatchKeyEvent(e);
    }

    /* ---------- Mola hatırlatıcı ---------- */

    private final Runnable breakAlert = new Runnable() {
        @Override public void run() {
            int m = rp.getInt("r_break", 0);
            if (m == 0 || isFinishing()) return;
            pauseScroll();
            new AlertDialog.Builder(ReaderActivity.this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Mola zamanı 👀")
                .setMessage(m + " dakikadır okuyorsun. 20 saniye kadar uzağa bakıp gözlerini dinlendir.")
                .setPositiveButton("Tamam", null)
                .show();
            scheduleBreak();
        }
    };

    private void scheduleBreak() {
        handler.removeCallbacks(breakAlert);
        int m = rp.getInt("r_break", 0);
        if (m > 0) handler.postDelayed(breakAlert, m * 60_000L);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * Yenile: önce bozuk resimleri sayfayı kapatmadan tekrar dener (yerin değişmez).
     * Bozuk resim bulunamazsa sayfayı yeniden yükler ve kaldığın yere geri iner.
     */
    private void refresh() {
        if (offlineShown) {
            // Çevrimdışı kopyadan sitedeki canlı sayfaya geç
            int i = indexOf(current);
            if (i >= 0) {
                offlineShown = false;
                updateBar();
                Toast.makeText(this, "Sitedeki sayfa açılıyor…", Toast.LENGTH_SHORT).show();
                web.loadUrl(urls.get(i));
            }
            return;
        }
        web.evaluateJavascript(FIX_JS, n -> {
            int count = 0;
            try { count = Integer.parseInt(n == null ? "0" : n.trim()); } catch (Exception ignored) { }
            if (count > 0) {
                Toast.makeText(this, count + " resim yeniden yükleniyor", Toast.LENGTH_SHORT).show();
                return;
            }
            web.evaluateJavascript("scrollY+','+document.documentElement.scrollHeight", pos -> {
                try {
                    String[] p = pos.replace("\"", "").split(",");
                    restoreY = (int) Double.parseDouble(p[0]);
                    double h = Double.parseDouble(p[1]);
                    restoreRatio = h > 0 ? restoreY / h : -1;
                } catch (Exception e) {
                    restoreY = -1;
                }
                Toast.makeText(this, "Sayfa yenileniyor…", Toast.LENGTH_SHORT).show();
                noSaveUntil = Long.MAX_VALUE;
                web.reload();
            });
        });
    }

    /** Resimler yüklendikçe sayfa uzar; 10 sn boyunca kaldığın yere tekrar tekrar iner. Dokununca bırakır. */
    private void restoreScroll() {
        int y = restoreY;
        double r = restoreRatio;
        restoreY = -1;
        noSaveUntil = System.currentTimeMillis() + 11000;
        web.evaluateJavascript("(function(){var y=" + y + ",r=" + r + ",t=0,stop=false;"
            + "addEventListener('touchstart',function(){stop=true;},{once:true,passive:true});"
            + "var h=setInterval(function(){if(stop||t++>40){clearInterval(h);return;}"
            + "var H=document.documentElement.scrollHeight,target=(H>=y+innerHeight)?y:(r>0?r*H:y);"
            + "if(Math.abs(scrollY-target)>40)scrollTo(0,target);},250);})()", null);
    }

    private void loadChapters(String json) {
        try {
            JSONArray arr = new JSONArray(json == null ? "[]" : json);
            List<Object[]> tmp = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONArray c = arr.getJSONArray(i);
                tmp.add(new Object[]{c.getDouble(0), c.getString(1)});
            }
            tmp.sort((a, b) -> Double.compare((double) a[0], (double) b[0]));
            for (Object[] c : tmp) {
                nums.add(new double[]{(double) c[0]});
                urls.add((String) c[1]);
            }
        } catch (Exception ignored) { }
    }

    private int indexOf(double num) {
        for (int i = 0; i < nums.size(); i++) if (nums.get(i)[0] == num) return i;
        return -1;
    }

    private void open(double num) {
        int i = indexOf(num);
        if (i < 0) {
            if (nums.isEmpty()) { finish(); return; }
            i = nums.size() - 1;
        }
        current = nums.get(i)[0];
        loadSavedPos(current);
        stopAutoScroll();
        endFab.setVisibility(View.GONE);
        setHeaderHidden(false);
        updateBar();
        java.io.File archive = Offline.archiveFile(this, seriesUrl, current);
        // Sayfa kaydı bazı sitelerde boş (beyaz) çıkıyor: internet varken sitenin kendisini aç
        if (archive != null && Offline.online(this)) archive = null;
        if (archive != null) {
            // Sayfa olarak kaydedilmiş bölüm
            offlineShown = true;
            updateBar();
            web.getSettings().setAllowFileAccess(true);
            web.loadUrl(android.net.Uri.fromFile(archive).toString());
        } else if (Offline.has(this, seriesUrl, current) && Offline.archiveFile(this, seriesUrl, current) == null) {
            // Çevrimdışı kopya var: beklemeden telefondan aç (internet gerekmez)
            offlineShown = true;
            Tercume.enqueue(this, Offline.chapterDir(this, seriesUrl, current), true); // henüz çevrilmediyse önce bunu çevir
            updateBar();
            web.loadDataWithBaseURL(Offline.baseUrl(seriesUrl, current), Offline.pageHtml(this, seriesUrl, current),
                "text/html", "utf-8", null);
        } else {
            web.loadUrl(urls.get(i));
        }
    }

    private void step(int dir) {
        savePos(current);
        int i = indexOf(current);
        int j = i + dir;
        if (i < 0 || j < 0 || j >= nums.size()) return;
        if (Offline.has(this, seriesUrl, nums.get(j)[0])) { open(nums.get(j)[0]); return; } // telefonda kayıtlı
        if (dir == 1 && urls.get(j).equals(preUrl)) { showPreloaded(nums.get(j)[0]); return; }
        open(nums.get(j)[0]);
    }

    // ------------------------------------------------------------------ Türkçe çeviri

    /** "TR ✓" Gemini ile; Google/çevrimdışı ile çevrildiyse belli olsun. */
    private String trLabel(java.io.File dir) {
        String e = Tercume.engineOf(dir);
        return e.contains("gemini") ? "TR ✓" : e.contains("google") ? "TR · Google" : e.contains("offline") ? "TR · basit" : "TR ✓";
    }

    /** "AI" düğmesi: bölümü sadece Gemini ile yeniden çevirir; olmazsa sebebini söyler, eski çeviri kalır. */
    private void aiTranslate() {
        final double num = current;
        if (trNum >= 0) { Toast.makeText(this, "Bir çeviri sürüyor…", Toast.LENGTH_SHORT).show(); return; }
        if (TrPrefs.key(this).isEmpty()) {
            new android.app.AlertDialog.Builder(this, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("AI çevirisi için Gemini anahtarı gerekli")
                .setMessage("Google Çeviri cümleleri kelime kelime çeviriyor. Yapay zekâ (Gemini) bütün bölümü anlamıyla çevirir.\n\n"
                    + "Ücretsiz anahtarı aistudio.google.com/apikey adresinden alıp Türkçe çeviri ayarlarına yapıştır.")
                .setPositiveButton("Ayarlara git", (d, w) -> startActivity(new android.content.Intent(this, CeviriAyar.class)))
                .setNegativeButton("Vazgeç", null)
                .show();
            return;
        }
        java.io.File dir = Offline.chapterDir(this, seriesUrl, num);
        trNum = num;
        aiMode = true;
        aiBtn.setVisibility(View.GONE);
        trBtn.setText("AI…");
        Tercume.enqueueAi(this, dir);
        trH.removeCallbacks(trPoll);
        trH.postDelayed(trPoll, 800);
        Toast.makeText(this, "Bölüm yapay zekâ ile çevriliyor; bitince kendiliğinden yenilenir.", Toast.LENGTH_LONG).show();
    }

    /** Uzun basınca: bu bölümün çevirisini silip yeniden çevir. */
    private void redoTranslation() {
        final double num = current;
        if (!Offline.has(this, seriesUrl, num)) { translateNow(); return; }
        final java.io.File dir = Offline.chapterDir(this, seriesUrl, num);
        String e = Tercume.engineOf(dir);
        new android.app.AlertDialog.Builder(this, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("Bu bölümü yeniden çevir")
            .setMessage((e.isEmpty() ? "" : "Şu anki çeviri: " + (e.contains("gemini") ? "Gemini" : e.contains("google") ? "Google Çeviri" : e) + "\n\n")
                + "Çeviri silinip baştan yapılsın mı? (Gemini anahtarın çalışıyorsa Gemini ile çevrilir)")
            .setPositiveButton("Yeniden çevir", (d, w) -> {
                Tercume.redo(this, dir);
                if (current == num) { savePos(num); open(num); }
                trNum = -1;
                translateNow();
            })
            .setNegativeButton("Vazgeç", null)
            .show();
    }

    private void translateNow() {
        final double num = current;
        int i = indexOf(num);
        if (i < 0) return;
        if (trNum == num) {
            Toast.makeText(this, "Bu bölüm çevriliyor…", Toast.LENGTH_SHORT).show();
            return;
        }
        final java.io.File dir = Offline.chapterDir(this, seriesUrl, num);
        if (Offline.has(this, seriesUrl, num) && Tercume.isDone(dir)) {
            if (Tercume.alreadyTurkish(dir)) Toast.makeText(this, "Bu bölüm zaten Türkçe.", Toast.LENGTH_SHORT).show();
            else if (!offlineShown) { savePos(num); open(num); }
            else Toast.makeText(this, "Bu bölüm Türkçe ✓ (sağ alttaki EN düğmesiyle aslına bakabilirsin)", Toast.LENGTH_LONG).show();
            return;
        }
        // Yeni yöntemle de resimleri indirilemeyip sayfa olarak kaydedilmiş: doğrudan ekrandan kaydet
        if (Offline.archiveFile(this, seriesUrl, num) != null && !Offline.staleArchive(this, seriesUrl, num)) {
            captureFromScreen(num);
            return;
        }
        trNum = num;
        trSwapped.clear();
        final String url = urls.get(i);
        final android.content.Context app = getApplicationContext();
        trBtn.setText("İndir…");
        new Thread(() -> {
            String err = null;
            try { Offline.saveNow(app, seriesUrl, num, url); } catch (Exception e) { err = e.getMessage(); }
            final String fe = err;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (fe != null && fe.contains("giriş")) {
                    trNum = -1;
                    trBtn.setText("Çevir");
                    showLoginHelp();
                    return;
                }
                if (fe != null || !Offline.has(this, seriesUrl, num)) {
                    trNum = -1;
                    trBtn.setText("Çevir");
                    Toast.makeText(this, "Bölüm indirilemedi" + (fe != null ? ": " + fe : ""), Toast.LENGTH_LONG).show();
                    return;
                }
                if (Offline.archiveFile(this, seriesUrl, num) != null) {
                    // Resimler indirilemedi: okuyucuda açıp ekrandan kaydet
                    trNum = -1;
                    captureFromScreen(num);
                    return;
                }
                Tercume.enqueueNow(app, dir);
                // telefondaki kopyaya geç: çevrilen sayfalar yerinde değişebilsin
                if (current == num && !offlineShown) { savePos(num); open(num); }
                trH.removeCallbacks(trPoll);
                trH.postDelayed(trPoll, 1000);
            });
        }).start();
        trH.removeCallbacks(trPoll);
        trH.postDelayed(trPoll, 700);
    }

    /** Her saniye: ilerlemeyi göster, çevrilen sayfaları ekranda yerinde değiştir. */
    private final Runnable trPoll = new Runnable() {
        @Override public void run() {
            if (isFinishing() || trNum < 0) return;
            java.io.File dir = Offline.chapterDir(ReaderActivity.this, seriesUrl, trNum);
            boolean saved = Offline.has(ReaderActivity.this, seriesUrl, trNum);
            if (!saved) {
                int[] p = Offline.progress();
                trBtn.setText(p[1] > 0 ? "İndir " + p[0] + "/" + p[1] : "İndir…");
                trH.postDelayed(this, 1000);
                return;
            }
            if (aiMode) {
                String r = Tercume.aiResult(dir);
                if (r == null) {
                    int[] p = Tercume.progressOf(dir);
                    trBtn.setText(p != null && p[1] > 0 ? "AI " + p[0] + "/" + p[1] : "AI sırada…");
                    trH.postDelayed(this, 1000);
                    return;
                }
                double n = trNum;
                trNum = -1;
                aiMode = false;
                if (r.isEmpty()) {
                    Toast.makeText(ReaderActivity.this, "Yapay zekâ çevirisi hazır ✓", Toast.LENGTH_SHORT).show();
                    web.clearCache(false); // aynı adlı resimlerin eskisi görünmesin
                    if (current == n) { savePos(n); open(n); } else updateBar();
                } else {
                    updateBar();
                    new android.app.AlertDialog.Builder(ReaderActivity.this, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                        .setTitle("AI çevirisi yapılamadı")
                        .setMessage("Gemini: " + r + "\n\nMevcut çeviri olduğu gibi kaldı. Anahtarı Türkçe çeviri ayarlarında \"Dene\" ile kontrol edebilirsin.")
                        .setPositiveButton("Ayarlar", (d, w) -> startActivity(new android.content.Intent(ReaderActivity.this, CeviriAyar.class)))
                        .setNegativeButton("Tamam", null)
                        .show();
                }
                return;
            }
            if (current == trNum && offlineShown && web.getProgress() >= 100) swapTranslated(dir); // sayfa yüklendiyse
            if (Tercume.isDone(dir)) {
                boolean turkish = Tercume.alreadyTurkish(dir);
                double n = trNum;
                trNum = -1;
                trBtn.setText(turkish ? "Çevir" : trLabel(dir));
                Toast.makeText(ReaderActivity.this, turkish ? "Bu bölüm zaten Türkçe." : "Bölüm Türkçe ✓", Toast.LENGTH_SHORT).show();
                // TR/EN düğmesi de gelsin diye bir kez yenile (kaldığın yer korunur)
                if (!turkish && current == n && offlineShown) { savePos(n); open(n); }
                return;
            }
            int[] p = Tercume.progressOf(dir);
            trBtn.setText(p != null && p[1] > 0 ? "Çevir " + p[0] + "/" + p[1] : "Sırada…");
            trH.postDelayed(this, 1000);
        }
    };

    /** tr.json'daki yeni çevrilen resimleri sayfada çevirileriyle değiştirir (sayfa yenilenmez). */
    private void swapTranslated(java.io.File dir) {
        org.json.JSONObject pages = Tercume.pages(dir);
        if (pages == null) return;
        String base = Offline.baseUrl(seriesUrl, trNum);
        StringBuilder js = new StringBuilder();
        java.util.Iterator<String> it = pages.keys();
        while (it.hasNext()) {
            String name = it.next();
            int n = pages.optInt(name, 0);
            if (n <= 0 || trSwapped.contains(name)) continue;
            trSwapped.add(name);
            String stem = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
            js.append("__mtSwap(").append(org.json.JSONObject.quote(name)).append(',')
              .append(org.json.JSONObject.quote(base + "t_" + stem + "_")).append(',').append(n).append(");");
        }
        if (js.length() == 0) return;
        web.evaluateJavascript("(function(){window.__mtSwap=window.__mtSwap||function(n,p,k){"
            + "var a=document.images;for(var i=0;i<a.length;i++){var im=a[i];if(im.dataset.tr||im.className=='o')continue;"
            + "var s=im.getAttribute('src')||'';if(s.slice(-n.length-1)!='/'+n)continue;"
            + "var sp=document.createElement('span');sp.className='t';sp.style.display='block';"
            + "for(var j=0;j<k;j++){var x=document.createElement('img');x.src=p+j+'.jpg';x.style.minHeight='0';sp.appendChild(x);}"
            + "im.dataset.tr='1';im.parentNode.insertBefore(sp,im);im.style.display='none';return;}};"
            + js + "})();", null);
    }


    // ------------------------------------------------------------------ ekrandan kaydetme (resimleri indirilemeyen siteler)

    private boolean capturing = false;
    private android.widget.TextView capOverlay;

    /** Önce sayfayı sonuna kadar kaydırıp her şeyi yükletir, sonra okuma alanını ölçer. */
    private static final String CAP_SCROLL_JS =
        "(function(){if(window.__mtCs)return;window.__mtCs=1;var y=0,n=0;var t=setInterval(function(){"
        + "document.querySelectorAll('img[loading=lazy]').forEach(function(i){i.loading='eager';});"
        + "y+=Math.max(innerHeight,600)*1.5;scrollTo(0,y);n++;"
        + "if(y>document.documentElement.scrollHeight+innerHeight||n>600){clearInterval(t);scrollTo(0,0);window.__mtCs=2;}},220);})()";

    private static final String CAP_AREA_JS =
        "(function(){if(window.__mtCs!==2)return '';"
        + "var all=document.querySelectorAll('body *');for(var i=0;i<all.length;i++){var p=getComputedStyle(all[i]).position;"
        + "if(p=='fixed'||p=='sticky')all[i].style.setProperty('display','none','important');}"
        + "var els=document.querySelectorAll('img,canvas'),t=1e9,b=0,l=1e9,r=0,n=0,W=innerWidth;"
        + "for(var i=0;i<els.length;i++){var q=els[i].getBoundingClientRect();if(q.width<W*0.5||q.height<100)continue;n++;"
        + "var top=q.top+scrollY;if(top<t)t=top;if(top+q.height>b)b=top+q.height;if(q.left<l)l=q.left;if(q.right>r)r=q.right;}"
        + "return JSON.stringify({n:n,t:t,b:b,l:Math.max(0,l),r:Math.min(W,r),vh:innerHeight,dpr:devicePixelRatio});})()";

    private static final String CAP_READY_JS =
        "(function(){var e=document.querySelectorAll('img');for(var i=0;i<e.length;i++){var q=e[i].getBoundingClientRect();"
        + "if(q.bottom>0&&q.top<innerHeight&&q.width>innerWidth*0.5&&!(e[i].complete&&e[i].naturalWidth>0))return 0;}return 1;})()";

    /**
     * Resimleri indirilemeyen sitelerde: bölümü okuyucuda açıp aşağı kaydırarak ekranda görüneni
     * resim resim kaydeder. Site resimleri nasıl gösterirse göstersin çalışır.
     */
    private void captureFromScreen(final double num) {
        int i = indexOf(num);
        if (i < 0 || capturing) return;
        if (current != num) { Toast.makeText(this, "Önce bu bölümü aç.", Toast.LENGTH_SHORT).show(); return; }
        capturing = true;
        trNum = num;
        trBtn.setText("Kayıt…");
        capOverlay = new android.widget.TextView(this);
        capOverlay.setBackgroundColor(0xE6141218);
        capOverlay.setTextColor(Color.WHITE);
        capOverlay.setTextSize(16);
        capOverlay.setGravity(Gravity.CENTER);
        capOverlay.setPadding(dp(24), dp(24), dp(24), dp(24));
        capOverlay.setText("Bu site resimlerini indirmeye izin vermiyor.\nBölüm ekrandan kaydediliyor…");
        capOverlay.setClickable(true);
        ((FrameLayout) web.getParent()).addView(capOverlay, new FrameLayout.LayoutParams(-1, -1));
        final String url = urls.get(i);
        offlineShown = false;
        web.loadUrl(url);
        final long start = android.os.SystemClock.uptimeMillis();
        trH.postDelayed(new Runnable() {
            @Override public void run() {
                if (!capturing) return;
                if (android.os.SystemClock.uptimeMillis() - start > 120000) { captureFail("Sayfa yüklenemedi."); return; }
                if (web.getProgress() < 100) { trH.postDelayed(this, 700); return; }
                web.evaluateJavascript(LOCK_JS, locked -> {
                    if ("true".equals(locked)) {
                        captureEnd();
                        trNum = -1;
                        trBtn.setText("Çevir");
                        showLoginHelp();
                        return;
                    }
                    captureMeasure(this, num, url);
                });
            }
        }, 1500);
    }

    /** Sayfada "kilitli bölüm / giriş yapın" yazıyor mu? */
    static final String LOCK_JS =
        "(function(){var t=(document.body?document.body.innerText:'').toLowerCase();"
        + "return /kilitli b[öo]l[üu]m|b[öo]l[üu]m[üu] g[öo]r[üu]nt[üu]lemek i[çc]in|okumak i[çc]in giri[şs]|login to (read|view|continue)|sign in to (read|view)|"
        + "log in to (read|view)|this chapter is locked|members only|unlock this chapter/.test(t);})()";

    /** Kilitli bölüm: siteye okuyucunun içinden giriş yapmayı anlatır. */
    private void showLoginHelp() {
        new android.app.AlertDialog.Builder(this, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("Bu bölüm için giriş gerekiyor")
            .setMessage("Site bu bölümü sadece giriş yapmış okuyuculara gösteriyor.\n\n"
                + "Sayfadaki \"Giriş yap\" düğmesine bas ve kendi hesabınla burada, okuyucunun içinde giriş yap. "
                + "Hesabın yoksa sitede ücretsiz üye olabilirsin.\n\n"
                + "Bir kez giriş yapman yeter: oturum uygulamada saklanır; bölüm indirme ve çeviri de bu oturumu kullanır. "
                + "Giriş yaptıktan sonra bölümü yenile (↻) ve tekrar Çevir'e bas.\n\n"
                + "Not: \"Google ile giriş\" bazı sitelerde uygulama içinde çalışmaz; e-posta/şifre ya da Discord ile girişi dene.")
            .setPositiveButton("Tamam", null)
            .show();
    }

    private void captureMeasure(final Runnable retry, final double num, final String url) {
        {
            {
                web.evaluateJavascript(CAP_SCROLL_JS, null);
                web.evaluateJavascript(CAP_AREA_JS, v -> {
                    String json;
                    try { json = new org.json.JSONArray("[" + v + "]").getString(0); } catch (Exception e) { json = ""; }
                    if (!json.startsWith("{")) { trH.postDelayed(() -> captureMeasure(retry, num, url), 700); return; }
                    try {
                        org.json.JSONObject a = new org.json.JSONObject(json);
                        if (a.optInt("n") < 1 || a.optDouble("b") <= a.optDouble("t")) { captureFail("Sayfada bölüm resmi bulunamadı."); return; }
                        if (!capturing) return;
                        trH.postDelayed(() -> captureLoop(num, url, a), 1200);
                    } catch (Exception e) {
                        captureFail("Sayfa okunamadı.");
                    }
                });
            }
        }
    }

    private void captureLoop(final double num, final String url, final org.json.JSONObject a) {
        final float top = (float) a.optDouble("t"), bottom = (float) a.optDouble("b");
        final float left = (float) a.optDouble("l"), right = (float) a.optDouble("r");
        final float dpr = (float) a.optDouble("dpr", getResources().getDisplayMetrics().density);
        final java.io.File tmp = Offline.captureStart(this, seriesUrl, num);
        final java.util.List<String> names = new java.util.ArrayList<>();
        final float[] y = {top};
        final int[] tries = {0};
        final Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (!capturing) return;
            web.evaluateJavascript("scrollTo(0," + Math.round(y[0]) + ");", null);
            trH.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!capturing) return;
                    web.evaluateJavascript(CAP_READY_JS, ready -> {
                        if (!"1".equals(ready) && tries[0]++ < 8) { trH.postDelayed(this, 500); return; }
                        tries[0] = 0;
                        trH.postDelayed(() -> {
                            if (!capturing) return;
                            float sy = web.getScrollY() / dpr, vh = web.getHeight() / dpr;
                            float from = Math.max(y[0], sy), to = Math.min(bottom, sy + vh);
                            if (to - from < 2) { captureDone(num, url, tmp, names); return; }
                            try {
                                android.graphics.Bitmap full = android.graphics.Bitmap.createBitmap(web.getWidth(), web.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                                android.graphics.Canvas cv = new android.graphics.Canvas(full);
                                cv.translate(-web.getScrollX(), -web.getScrollY());
                                web.draw(cv);
                                int x0 = Math.max(0, Math.round(left * dpr)), x1 = Math.min(full.getWidth(), Math.round(right * dpr));
                                int y0 = Math.max(0, Math.round((from - sy) * dpr)), y1 = Math.min(full.getHeight(), Math.round((to - sy) * dpr));
                                if (x1 - x0 > 50 && y1 - y0 > 2) {
                                    android.graphics.Bitmap crop = android.graphics.Bitmap.createBitmap(full, x0, y0, x1 - x0, y1 - y0);
                                    String name = String.format(java.util.Locale.ROOT, "%03d.jpg", names.size());
                                    try (java.io.OutputStream os = new java.io.FileOutputStream(new java.io.File(tmp, name))) {
                                        crop.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, os);
                                    }
                                    names.add(name);
                                    if (crop != full) crop.recycle();
                                }
                                full.recycle();
                            } catch (Throwable t) {
                                captureFail("Ekran kaydedilemedi: " + t.getMessage());
                                return;
                            }
                            int pct = Math.round(100 * (to - top) / Math.max(1, bottom - top));
                            capOverlay.setText("Bu site resimlerini indirmeye izin vermiyor.\nBölüm ekrandan kaydediliyor… %" + Math.min(100, pct));
                            trBtn.setText("Kayıt %" + Math.min(100, pct));
                            if (to >= bottom - 1 || to <= y[0]) { captureDone(num, url, tmp, names); return; }
                            y[0] = to;
                            step[0].run();
                        }, 250);
                    });
                }
            }, 450);
        };
        step[0].run();
    }

    private void captureDone(double num, String url, java.io.File tmp, java.util.List<String> names) {
        if (names.size() < 1) { captureFail("Ekrandan bir şey kaydedilemedi."); return; }
        try {
            Offline.captureCommit(this, seriesUrl, num, url, tmp, names);
        } catch (Exception e) {
            captureFail("Kaydedilemedi: " + e.getMessage());
            return;
        }
        captureEnd();
        Kayit.add("Bölüm ekrandan kaydedildi: " + names.size() + " parça");
        trNum = -1;
        if (current == num) { savePos(num); open(num); }
        translateNow(); // artık resimleri var: çeviriye başla
    }

    private void captureFail(String msg) {
        captureEnd();
        trNum = -1;
        trBtn.setText("Çevir");
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void captureEnd() {
        capturing = false;
        if (capOverlay != null) {
            ((android.view.ViewGroup) capOverlay.getParent()).removeView(capOverlay);
            capOverlay = null;
        }
    }

    private void updateBar() {
        int i = indexOf(current);
        label.setText((seriesTitle == null ? "" : seriesTitle + " · ") + "Bölüm " + Parser.fmt(current)
            + (offlineShown ? " · çevrimdışı" : ""));
        if (trBtn != null && trNum < 0) {
            boolean tr = current >= 0 && Offline.has(this, seriesUrl, current)
                && Tercume.isDone(Offline.chapterDir(this, seriesUrl, current))
                && !Tercume.alreadyTurkish(Offline.chapterDir(this, seriesUrl, current));
            trBtn.setText(tr ? trLabel(Offline.chapterDir(this, seriesUrl, current)) : "Çevir");
            String eng = tr ? Tercume.engineOf(Offline.chapterDir(this, seriesUrl, current)) : "";
            aiBtn.setVisibility(tr && !eng.contains("gemini") ? View.VISIBLE : View.GONE);
        }
        prevBtn.setEnabled(i > 0);
        prevBtn.setAlpha(i > 0 ? 1f : 0.35f);
        nextBtn.setEnabled(i >= 0 && i < nums.size() - 1);
        nextBtn.setAlpha(i >= 0 && i < nums.size() - 1 ? 1f : 0.35f);
    }

    /** Sayfa yüklendi: sitenin kendi düğmesiyle geçildiyse bölüm numarasını linkten bul. */
    private void onChapterShown(String url) {
        try {
            String path = new URL(url).getPath().replaceAll("/+$", "");
            if (path.equals(seriesPath) || current < 0 && !path.startsWith(seriesPath + "/")) return; // seri sayfası
            if (path.startsWith(seriesPath + "/")) {
                Double n = Parser.numFromPath(path.substring(seriesPath.length() + 1));
                if (n != null) current = n;
            }
        } catch (Exception ignored) { }
        updateBar();
        markRead(current);
        schedulePreload();
    }

    private void markRead(double num) {
        if (num < 0) return;
        SonActivity.kaydet(getSharedPreferences(Checker.PREFS, MODE_PRIVATE), seriesUrl, seriesTitle, bolumlerJson(), num);
        final String series = seriesUrl;
        final Context ctx = getApplicationContext();
        new Thread(() -> {
            SharedPreferences prefs = ctx.getSharedPreferences(Checker.PREFS, MODE_PRIVATE);
            String token = prefs.getString("token", "");
            if (token.isEmpty()) return;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    Checker.GhFile f = Checker.ghGet(token, "list.json");
                    JSONArray list = new JSONArray(f.text == null ? "[]" : f.text);
                    boolean changed = false;
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject it = list.getJSONObject(i);
                        if (!series.equals(it.optString("url"))) continue;
                        double prev = it.isNull("lastRead") ? -1 : it.optDouble("lastRead", -1);
                        if (num > prev) { it.put("lastRead", num); changed = true; }
                    }
                    if (!changed) return;
                    Checker.ghPut(token, "list.json", list.toString(1) + "\n", f.sha, "Okundu: " + Parser.fmt(num));
                    return;
                } catch (Checker.ConflictException e) {
                    // arada başka yerden yazıldı, bir kez daha dene
                } catch (Exception e) {
                    return;
                }
            }
        }).start();
    }

    /* ---------- Asistan uygulamasından gelen komutlar ---------- */

    private String bolumlerJson() {
        JSONArray a = new JSONArray();
        try { for (int i = 0; i < nums.size(); i++) a.put(new JSONArray().put(nums.get(i)[0]).put(urls.get(i))); } catch (Exception ignored) { }
        return a.toString();
    }

    private final android.content.BroadcastReceiver asistan = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String is = String.valueOf(i.getStringExtra("is"));
            boolean oldu = true;
            switch (is) {
                case "sonraki": step(1); break;
                case "onceki": step(-1); break;
                case "kaydir": startAutoScroll(); break;
                case "dur": oldu = autoScroll; stopAutoScroll(); break;
                default: oldu = false;
            }
            if (isOrderedBroadcast()) setResultCode(oldu ? 1 : 0);
        }
    };

    private void asistanDinle(boolean ac) {
        try {
            if (!ac) { unregisterReceiver(asistan); return; }
            android.content.IntentFilter f = new android.content.IntentFilter("com.yildiz.manga.KOMUT");
            if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(asistan, f, Context.RECEIVER_EXPORTED);
            else registerReceiver(asistan, f);
        } catch (Exception ignored) { }
    }

    /* ---------- Kaldığın satır ---------- */
    // Her seri için en son okunan bölümün konumu saklanır: {num, y, h, p} (p = okunan oran)

    static String posKey(String seriesUrl) { return "pos:" + seriesUrl; }

    private void loadSavedPos(double num) {
        restoreY = -1;
        noSaveUntil = Long.MAX_VALUE; // yükleme bitene kadar
        try {
            String t = getSharedPreferences(Checker.PREFS, MODE_PRIVATE).getString(posKey(seriesUrl), null);
            if (t == null) return;
            JSONObject o = new JSONObject(t);
            if (o.getDouble("num") != num || o.getDouble("p") >= 0.95 || o.getInt("y") < 300) return;
            restoreY = o.getInt("y");
            double h = o.getDouble("h");
            restoreRatio = h > 0 ? restoreY / h : -1;
            Toast.makeText(this, "Kaldığın yere iniliyor…", Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) { }
    }

    private void savePos(double num) {
        if (num < 0 || web == null || System.currentTimeMillis() < noSaveUntil) return;
        final String key = posKey(seriesUrl);
        web.evaluateJavascript("scrollY+','+document.documentElement.scrollHeight+','+innerHeight", v -> {
            try {
                if (System.currentTimeMillis() < noSaveUntil) return;
                String[] p = v.replace("\"", "").split(",");
                int y = (int) Double.parseDouble(p[0]);
                double h = Double.parseDouble(p[1]);
                double vh = Double.parseDouble(p[2]);
                if (h <= vh * 1.5) return; // sayfa daha yüklenmemiş
                JSONObject o = new JSONObject();
                o.put("num", num);
                o.put("y", y);
                o.put("h", h);
                o.put("p", Math.min(1, (y + vh) / h));
                o.put("at", System.currentTimeMillis());
                getSharedPreferences(Checker.PREFS, MODE_PRIVATE).edit().putString(key, o.toString()).apply();
            } catch (Exception ignored) { }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        asistanDinle(true);
        handler.postDelayed(saver, 4000);
        scheduleBreak();
        applyMusic();
    }

    /** Giriş/oturum açma sayfası mı? (başka siteden giriş: Discord, Google, Facebook…) */
    static boolean isLoginUrl(Uri u) {
        String h = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
        String p = (u.getPath() == null ? "" : u.getPath()).toLowerCase(java.util.Locale.ROOT) + "?" + String.valueOf(u.getQuery()).toLowerCase(java.util.Locale.ROOT);
        if (h.endsWith("discord.com") || h.endsWith("discordapp.com") || h.equals("accounts.google.com") || h.endsWith("facebook.com")
            || h.equals("appleid.apple.com") || h.endsWith("twitter.com") || h.equals("x.com") || h.endsWith("patreon.com")) return true;
        return p.contains("login") || p.contains("signin") || p.contains("sign-in") || p.contains("oauth") || p.contains("auth")
            || p.contains("giris") || p.contains("register") || p.contains("uye") || p.contains("account") || p.contains("hesap");
    }

    @Override
    protected void onPause() {
        // Siteye yapılan giriş (oturum çerezi) kaybolmasın; indirici de aynı oturumu kullanır
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        asistanDinle(false);
        if (capturing) captureFail("Ekrandan kayıt yarıda kaldı.");
        handler.removeCallbacks(saver);
        handler.removeCallbacks(breakAlert);
        Music.stop(this);
        ytPause();
        pauseScroll();
        savePos(current);
        super.onPause();
    }

    private void close() {
        if (isTaskRoot()) startActivity(new Intent(this, MainActivity.class));
        finish();
    }

    @Override
    public void onBackPressed() {
        if (panel.getVisibility() == View.VISIBLE) { togglePanel(); return; }
        close(); // geri tuşu listeye döndürür
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (yt != null) yt.destroy();
        if (pre != null) pre.destroy();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
