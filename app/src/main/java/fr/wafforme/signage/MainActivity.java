package fr.wafforme.signage;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ConsoleMessage;
import android.webkit.SslErrorHandler;
import android.net.http.SslError;
import org.json.JSONObject;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * WAF Signage — appli plein écran pour les boîtiers Android des écrans du club.
 *
 * 1. Page locale assets/boot.html : animation de lancement, puis
 *    - écran déjà configuré → lecture après un court compte à rebours ;
 *    - sinon → association par code (Écrans → Associer un écran) ou choix
 *      d'un écran existant.
 * 2. Lecture : https://signage.waf-forme.fr/player/?screen=<slug>
 * 3. Menu caché : touche MENU, appui long sur OK, ou 5 tapotements dans le
 *    coin en haut à gauche (écran tactile).
 * 4. Coupure réseau / page en erreur → écran « Hors connexion » qui
 *    réessaie tout seul et relance la lecture dès que le réseau revient.
 */
public class MainActivity extends Activity {

    static final String BASE = BuildConfig.BASE_URL;
    static final String BOOT = "file:///android_asset/boot.html";

    private WebView web;
    private android.widget.FrameLayout root;
    private NativeVideo video;
    private DmxOutput dmx;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean inPlayer = false;
    private boolean pairing  = false;
    private boolean checkedThisRun = false;  // vérif. de mise à jour faite depuis le lancement   // page d'appairage du serveur (player/pair.php)

    // Menu caché
    private long okDownAt = 0;
    private int cornerTaps = 0;
    private long firstTapAt = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("waf", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        // Racine : lecteur vidéo natif en dessous, page web (transparente) au-dessus
        root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0d0b0b"));
        setContentView(root);
        applyDisplayMode();
        video = new NativeVideo(this, root, code -> ui.post(() -> { if (web != null) web.evaluateJavascript(code, null); }));
        buildWebView();
        // Lumières : adaptateur USB-DMX (FT232R) branché sur la box → lyres pilotées par les playlists
        // + ruban LED Bluetooth (Lotus Lantern X) : autorisation Bluetooth demandée à l'écran si besoin
        dmx = new DmxOutput(this, perms -> ui.post(() -> { if (Build.VERSION.SDK_INT >= 23) try { requestPermissions(perms, 77); } catch (Throwable ignored) {} }));
        dmx.connect();
        hideSystemUi();
        ui.postDelayed(updateTick, 3 * 60 * 1000L);   // 1re vérification 3 min après le lancement
        // TV (Mi TV…) : relance de l'affichage au rallumage / après une autre appli
        KeepAliveService.start(this);
        loadBoot(getIntent() != null && getIntent().getBooleanExtra("fromBoot", false) ? "#boot" : "");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Adaptateur DMX branché pendant que l'appli tourne
        if (dmx != null && intent != null && android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) dmx.connect();
        // Touche HOME quand l'appli est le lanceur : on reste sur l'écran en cours
        hideSystemUi();
    }

    // ── v2.2 : vidéo YouTube en H.264 + sortie vidéo en 1080p ──
    private static final String H264_JS =
        "(function(){var bad=/vp0?9|av01|av1|vp8/i;" +
        "try{if(window.MediaSource&&MediaSource.isTypeSupported){var o=MediaSource.isTypeSupported.bind(MediaSource);" +
        "MediaSource.isTypeSupported=function(t){return bad.test(t)?false:o(t);};}}catch(e){}" +
        "try{if(window.ManagedMediaSource&&ManagedMediaSource.isTypeSupported){var m=ManagedMediaSource.isTypeSupported.bind(ManagedMediaSource);" +
        "ManagedMediaSource.isTypeSupported=function(t){return bad.test(t)?false:m(t);};}}catch(e){}" +
        "try{var c=HTMLMediaElement.prototype.canPlayType;HTMLMediaElement.prototype.canPlayType=function(t){return bad.test(t)?'':c.call(this,t);};}catch(e){}" +
        "try{if(navigator.mediaCapabilities&&navigator.mediaCapabilities.decodingInfo){var d=navigator.mediaCapabilities.decodingInfo.bind(navigator.mediaCapabilities);" +
        "navigator.mediaCapabilities.decodingInfo=function(c){var t=c&&c.video&&c.video.contentType||'';" +
        "return bad.test(t)?Promise.resolve({supported:false,smooth:false,powerEfficient:false}):d(c);};}}catch(e){}})();";
    private String h264State = "?", resState = "?";

    private long ramMb() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return mi.totalMem / 1048576L;
        } catch (Throwable e) { return 0; }
    }

    /**
     * Sortie vidéo : si la box envoie du 4K (alors que l'affichage est prévu en 1080p), on lui demande
     * du 1920×1080 pour cette appli → 4 fois moins de pixels à dessiner, beaucoup plus fluide.
     * Désactivable : réglage « res » = "native".
     */
    private void applyDisplayMode() {
        if (Build.VERSION.SDK_INT < 23) { resState = "non réglable (Android trop ancien)"; return; }
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode cur = d.getMode();
            if ("native".equals(prefs.getString("res", "auto"))) { resState = "native (" + cur.getPhysicalWidth() + "x" + cur.getPhysicalHeight() + ")"; return; }
            if (cur.getPhysicalWidth() <= 1920) { resState = "ok (" + cur.getPhysicalWidth() + "x" + cur.getPhysicalHeight() + ")"; return; }
            android.view.Display.Mode best = null;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() > 1920 || m.getPhysicalHeight() > 1080) continue;
                if (best == null) { best = m; continue; }
                long px = (long) m.getPhysicalWidth() * m.getPhysicalHeight(), bp = (long) best.getPhysicalWidth() * best.getPhysicalHeight();
                float dm = Math.abs(m.getRefreshRate() - cur.getRefreshRate()), db = Math.abs(best.getRefreshRate() - cur.getRefreshRate());
                if (px > bp || (px == bp && dm < db)) best = m;
            }
            if (best == null) { resState = "pas de mode 1080p (" + cur.getPhysicalWidth() + "x" + cur.getPhysicalHeight() + ")"; return; }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            getWindow().setAttributes(lp);
            resState = "1080p demandé (" + best.getPhysicalWidth() + "x" + best.getPhysicalHeight() + " " + Math.round(best.getRefreshRate()) + " Hz, au lieu de " + cur.getPhysicalWidth() + "x" + cur.getPhysicalHeight() + ")";
        } catch (Throwable e) { resState = "erreur"; }
    }

    /** Décodeurs vidéo matériels de la box (pour le Monitoring). */
    private static String hwCodecs() {
        StringBuilder sb = new StringBuilder();
        try {
            android.media.MediaCodecList l = new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS);
            String[][] want = {{"video/avc", "H.264"}, {"video/hevc", "HEVC"}, {"video/x-vnd.on2.vp9", "VP9"}, {"video/av01", "AV1"}};
            for (String[] w : want) {
                boolean hw = false;
                for (android.media.MediaCodecInfo ci : l.getCodecInfos()) {
                    if (ci.isEncoder()) continue;
                    boolean has = false; for (String t : ci.getSupportedTypes()) if (t.equalsIgnoreCase(w[0])) has = true;
                    if (!has) continue;
                    String n = ci.getName().toLowerCase(java.util.Locale.ROOT);
                    boolean sw = n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw.") || n.contains("ffmpeg");
                    if (Build.VERSION.SDK_INT >= 29) sw = sw || ci.isSoftwareOnly();
                    if (!sw) hw = true;
                }
                if (hw) sb.append(sb.length() > 0 ? ", " : "").append(w[1]);
            }
        } catch (Throwable ignored) {}
        return sb.length() > 0 ? sb.toString() : "aucun trouvé";
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void buildWebView() {
        web = new WebView(this);
        // Fond transparent : laisse voir le lecteur vidéo natif placé dessous
        // (la page peint elle-même son fond sombre partout ailleurs).
        // Pas de LAYER_TYPE_HARDWARE : ce calque forcé faisait saccader / noircir
        // les vidéos sur les box d'entrée de gamme.
        web.setBackgroundColor(Color.TRANSPARENT);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.setKeepScreenOn(true);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setUserAgentString(s.getUserAgentString() + " WAFSignageApp/" + BuildConfig.VERSION_NAME);

        // ── Allègement (v2.2), comme sur le PC Linux ──
        // Page d'affichage prioritaire sur tout le reste de la box
        if (Build.VERSION.SDK_INT >= 26) { try { web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true); } catch (Throwable ignored) {} }
        // Animations plus fluides (la page est pré-dessinée) si la box a assez de mémoire
        if (Build.VERSION.SDK_INT >= 23 && ramMb() >= 1500) { try { s.setOffscreenPreRaster(true); } catch (Throwable ignored) {} }
        // YouTube : on lui fait croire que seule la vidéo H.264 est lue → il envoie du H.264,
        // décodé par la puce vidéo de la box (le VP9 / AV1 est décodé par le processeur → saccades)
        h264State = "indisponible (WebView trop ancienne)";
        if (prefs.getBoolean("h264", true)) {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    WebViewCompat.addDocumentStartJavaScript(web, H264_JS, new java.util.HashSet<>(java.util.Arrays.asList(
                        "https://www.youtube.com", "https://youtube.com", "https://www.youtube-nocookie.com", "https://m.youtube.com")));
                    h264State = "actif";
                }
            } catch (Throwable e) { h264State = "erreur"; }
        } else h264State = "désactivé";

        web.addJavascriptInterface(new Bridge(), "WafApp");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public Bitmap getDefaultVideoPoster() {
                // Évite l'icône « play » grise avant le démarrage des vidéos
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }
            @Override public boolean onConsoleMessage(ConsoleMessage m) { return true; }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return catchPaired(r.getUrl().toString()); }
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return catchPaired(url); }
            @Override public void onPageStarted(WebView v, String url, Bitmap fav) { if (video != null) video.stop(false); catchPaired(url); }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (Build.VERSION.SDK_INT >= 21 && req.isForMainFrame()) onPlayerFailed();
            }
            @Override @SuppressWarnings("deprecation")
            public void onReceivedError(WebView v, int code, String desc, String url) {
                if (url != null && v.getUrl() != null && url.equals(v.getUrl())) onPlayerFailed();
            }
            @Override
            public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse res) {
                if (req.isForMainFrame() && res.getStatusCode() >= 500) onPlayerFailed();
            }
            @Override
            public void onReceivedSslError(WebView v, SslErrorHandler h, SslError err) {
                // Vieux boîtiers : autorité Let's Encrypt inconnue du système.
                // On accepte uniquement pour notre propre serveur (contenu d'affichage).
                String host = err != null && err.getUrl() != null ? Uri.parse(err.getUrl()).getHost() : null;
                String ours = Uri.parse(BASE).getHost();
                if (host != null && host.equals(ours) && err.getPrimaryError() == SslError.SSL_UNTRUSTED) h.proceed();
                else { h.cancel(); onPlayerFailed(); }
            }
            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                // Le moteur web a planté (mémoire) : on repart d'une WebView neuve
                ui.post(MainActivity.this::rebuild);
                return true;
            }
        });
        root.addView(web, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        web.requestFocus();
    }

    // ── Mises à jour : au lancement puis chaque nuit (3 h – 5 h) ──
    private final Runnable updateTick = new Runnable() {
        @Override public void run() {
            java.util.Calendar c = java.util.Calendar.getInstance();
            String today = c.get(java.util.Calendar.YEAR) + "-" + c.get(java.util.Calendar.DAY_OF_YEAR);
            int h = c.get(java.util.Calendar.HOUR_OF_DAY);
            boolean first = !checkedThisRun;
            if (first || (h >= 3 && h < 5 && !today.equals(prefs.getString("auto_check_day", "")))) {
                checkedThisRun = true;
                prefs.edit().putString("auto_check_day", today).apply();
                Updater.run(MainActivity.this, false, null);
            }
            ui.postDelayed(this, 30 * 60 * 1000L);
        }
    };

    private void rebuild() {
        if (video != null) video.stop(false);
        try { if (web != null) { ((android.view.ViewGroup) web.getParent()).removeView(web); web.destroy(); } } catch (Throwable ignored) {}
        buildWebView();
        hideSystemUi();
        String slug = prefs.getString("slug", "");
        if (!slug.isEmpty()) openPlayer(); else loadBoot("");
    }

    /**
     * Appairage : player/pair.php (système de code existant du serveur) se
     * redirige tout seul vers /player/?screen=<slug> une fois le code saisi
     * dans l'admin — on mémorise ce slug pour les prochains démarrages.
     */
    private boolean catchPaired(String url) {
        if (!pairing || url == null || !url.startsWith(BASE + "/player/")) return false;
        String slug = Uri.parse(url).getQueryParameter("screen");
        if (slug == null || slug.isEmpty()) return false;
        pairing = false;
        prefs.edit().putString("slug", slug).putString("label", "").apply();
        ui.post(() -> loadBoot("#paired"));
        return true;
    }

    void openPairing() {
        inPlayer = false;
        pairing = true;
        web.loadUrl(BASE + "/player/pair.php");
    }

    private void onPlayerFailed() {
        if (pairing) { pairing = false; ui.post(() -> loadBoot("#offline")); return; }
        if (!inPlayer) return;
        ui.post(() -> loadBoot("#offline"));
    }

    void loadBoot(String hash) {
        inPlayer = false;
        pairing = false;
        web.loadUrl(BOOT + hash);
    }

    void openPlayer() {
        String slug = prefs.getString("slug", "");
        if (slug.isEmpty()) { loadBoot(""); return; }
        inPlayer = true;
        web.loadUrl(BASE + "/player/?screen=" + Uri.encode(slug) + "&app=" + Uri.encode(BuildConfig.VERSION_NAME));
    }

    private void hideSystemUi() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @Override protected void onResume() { super.onResume(); KeepAliveService.visible = true; KeepAliveService.hiddenSince = 0; if (web != null) web.onResume(); hideSystemUi(); }
    @Override protected void onPause()  { KeepAliveService.visible = false; KeepAliveService.hiddenSince = System.currentTimeMillis(); if (video != null) video.stop(false); if (web != null) web.onPause(); super.onPause(); }

    // ── Touches télécommande ──────────────────────────────────────────
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (pairing) {
            // RETOUR / MENU sur la page du code → retour à la configuration
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_MENU) {
                if (e.getAction() == KeyEvent.ACTION_UP) loadBoot("#setup");
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        if (inPlayer) {
            if (k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_SETTINGS || k == KeyEvent.KEYCODE_INFO) {
                if (e.getAction() == KeyEvent.ACTION_UP) loadBoot("#menu");
                return true;
            }
            if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) {
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) okDownAt = System.currentTimeMillis();
                if (e.getAction() == KeyEvent.ACTION_UP && okDownAt > 0 && System.currentTimeMillis() - okDownAt > 1200) {
                    okDownAt = 0; loadBoot("#menu"); return true;
                }
                return true;
            }
            if (k == KeyEvent.KEYCODE_BACK) return true; // pas de sortie accidentelle
            return super.dispatchKeyEvent(e);
        }
        // Pages locales : RETOUR est géré par la page
        if (k == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) web.evaluateJavascript("window.appBack&&appBack()", null);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    // Écran tactile : 5 tapotements en 3 s dans le coin haut-gauche → menu
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (inPlayer && ev.getAction() == MotionEvent.ACTION_DOWN) {
            float lim = 140 * getResources().getDisplayMetrics().density;
            if (ev.getX() < lim && ev.getY() < lim) {
                long now = System.currentTimeMillis();
                if (now - firstTapAt > 3000) { firstTapAt = now; cornerTaps = 0; }
                if (++cornerTaps >= 5) { cornerTaps = 0; loadBoot("#menu"); return true; }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    // ── Pont JavaScript (boot.html → appli) ───────────────────────────
    class Bridge {
        @JavascriptInterface public String baseUrl()   { return BASE; }
        @JavascriptInterface public String version()   { return BuildConfig.VERSION_NAME; }
        @JavascriptInterface public String device()    { return Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE + " · IP " + localIp(); }
        @JavascriptInterface public String slug()      { return prefs.getString("slug", ""); }
        @JavascriptInterface public String label()     { return prefs.getString("label", ""); }

        @JavascriptInterface public void setScreen(String slug, String label) {
            prefs.edit().putString("slug", slug == null ? "" : slug).putString("label", label == null ? "" : label).apply();
        }
        @JavascriptInterface public void clearScreen() { prefs.edit().remove("slug").remove("label").apply(); }
        @JavascriptInterface public void start()       { ui.post(MainActivity.this::openPlayer); }
        @JavascriptInterface public void pair()        { ui.post(MainActivity.this::openPairing); }
        @JavascriptInterface public void restart()     { ui.post(MainActivity.this::rebuild); }

        /**
         * Requête HTTP faite par l'appli (pas par la page locale) : pas de
         * souci de CORS ni d'origine file://. Réponse renvoyée à la page par
         * window.__http(id, codeHttp, contenu) — code 0 = réseau injoignable.
         */
        @JavascriptInterface public void http(final String id, final String url) {
            new Thread(() -> {
                int code = 0; String body;
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(12000);
                    c.setUseCaches(false);
                    c.setRequestProperty("Cache-Control", "no-cache");
                    c.setRequestProperty("User-Agent", "WAFSignageApp/" + BuildConfig.VERSION_NAME);
                    code = c.getResponseCode();
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    body = in != null ? read(in) : "";
                } catch (Throwable t) {
                    code = 0;
                    body = t.getClass().getSimpleName() + ": " + t.getMessage();
                } finally {
                    if (c != null) c.disconnect();
                }
                final String js = "window.__http&&__http(" + JSONObject.quote(id) + "," + code + "," + JSONObject.quote(body) + ")";
                ui.post(() -> { if (web != null) web.evaluateJavascript(js, null); });
            }).start();
        }

        @JavascriptInterface public boolean online() {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo n = cm.getActiveNetworkInfo();
                return n != null && n.isConnected();
            } catch (Throwable t) { return true; }
        }

        /** Démarrage automatique possible ? (Android 10+ : permission « par-dessus les autres applis ») */
        @JavascriptInterface public boolean autostartOk() {
            // Avant Android 10, aucune permission n'est nécessaire pour se relancer seule
            return Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(MainActivity.this);
        }
        /** Revenir tout seul sur l'affichage (rallumage TV, autre appli laissée ouverte). */
        // v2.2 : allègement réglable depuis le menu de la box
        @JavascriptInterface public boolean optH264() { return prefs.getBoolean("h264", true); }
        @JavascriptInterface public boolean optRes1080() { return !"native".equals(prefs.getString("res", "auto")); }
        @JavascriptInterface public String optInfo() { return "YouTube H.264 : " + h264State + " · sortie : " + resState + " · décodeurs : " + hwCodecs(); }
        @JavascriptInterface public void setOpt(String k, boolean on) {
            if ("h264".equals(k)) prefs.edit().putBoolean("h264", on).apply();
            else if ("res".equals(k)) prefs.edit().putString("res", on ? "auto" : "native").apply();
            else return;
            ui.postDelayed(() -> appRestart(), 400);   // appliqué au redémarrage de l'appli
        }
        @JavascriptInterface public boolean keepFront() { return KeepAliveService.keepFront(MainActivity.this); }
        @JavascriptInterface public int keepFrontMinutes() { return KeepAliveService.returnMinutes(MainActivity.this); }
        @JavascriptInterface public void setKeepFront(boolean on) {
            prefs.edit().putBoolean("keep_front", on).apply();
            if (on) KeepAliveService.start(MainActivity.this);
        }
        /** Diagnostic complet de la box (envoyé au Monitoring par signage.js). */
        @JavascriptInterface public String deviceDiag() {
            JSONObject o = new JSONObject();
            try {
                o.put("maker", Build.MANUFACTURER); o.put("model", Build.MODEL); o.put("device", Build.DEVICE);
                o.put("board", Build.BOARD); o.put("hardware", Build.HARDWARE);
                if (Build.VERSION.SDK_INT >= 31) { try { o.put("soc", Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL); } catch (Throwable ignored) {} }
                o.put("android", Build.VERSION.RELEASE); o.put("sdk", Build.VERSION.SDK_INT);
                o.put("app", BuildConfig.VERSION_NAME);
                o.put("cores", Runtime.getRuntime().availableProcessors());
                try {
                    android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    o.put("ram_mb", mi.totalMem / 1048576L); o.put("ram_free_mb", mi.availMem / 1048576L); o.put("low_ram", am.isLowRamDevice());
                } catch (Throwable ignored) {}
                try {
                    android.view.Display d = getWindowManager().getDefaultDisplay();
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    d.getRealMetrics(dm);
                    o.put("screen", dm.widthPixels + "x" + dm.heightPixels); o.put("density", dm.densityDpi);
                    o.put("hz", Math.round(d.getRefreshRate()));
                    if (Build.VERSION.SDK_INT >= 23) {
                        android.view.Display.Mode m = d.getMode();
                        o.put("mode", m.getPhysicalWidth() + "x" + m.getPhysicalHeight());
                        int best = 0; String bestS = "";
                        for (android.view.Display.Mode x : d.getSupportedModes()) { int px = x.getPhysicalWidth() * x.getPhysicalHeight(); if (px > best) { best = px; bestS = x.getPhysicalWidth() + "x" + x.getPhysicalHeight(); } }
                        o.put("mode_max", bestS);
                    }
                } catch (Throwable ignored) {}
                try { if (Build.VERSION.SDK_INT >= 26) { android.content.pm.PackageInfo p = WebView.getCurrentWebViewPackage(); if (p != null) { o.put("webview", p.versionName); o.put("webview_pkg", p.packageName); } } } catch (Throwable ignored) {}
                try {
                    android.os.StatFs st = new android.os.StatFs(getFilesDir().getAbsolutePath());
                    o.put("disk_free_mb", st.getAvailableBytes() / 1048576L);
                } catch (Throwable ignored) {}
                // Adresse IP locale (Wi-Fi ou câble)
                try {
                    org.json.JSONArray ips = new org.json.JSONArray();
                    for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses())) {
                            if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) ips.put(ni.getName() + ":" + a.getHostAddress());
                        }
                    }
                    o.put("ip", ips);
                    o.put("root", Root.available() ? "oui" : "non");
                } catch (Throwable ignored) {}
                try {
                    android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                    android.net.NetworkInfo n = cm.getActiveNetworkInfo();
                    if (n != null) o.put("net", n.getTypeName());
                } catch (Throwable ignored) {}
                try {
                    if (Build.VERSION.SDK_INT >= 17) o.put("anim", Settings.Global.getFloat(getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f));
                } catch (Throwable ignored) {}
                try { o.put("yt_h264", h264State); o.put("res_out", resState); o.put("hw_video", hwCodecs()); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            return o.toString();
        }
        @JavascriptInterface public String androidInfo() {
            String wv = "";
            try { if (Build.VERSION.SDK_INT >= 26) { android.content.pm.PackageInfo p = WebView.getCurrentWebViewPackage(); if (p != null) wv = p.versionName; } } catch (Throwable ignored) {}
            return "Android " + Build.VERSION.RELEASE + (wv.isEmpty() ? "" : " · WebView " + wv);
        }
        @JavascriptInterface public void openAutostart() {
            ui.post(() -> {
                Intent i = Build.VERSION.SDK_INT >= 23
                        ? new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))
                        : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                if (!tryStart(i)) tryStart(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            });
        }

        @JavascriptInterface public boolean isLauncher() {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo r = getPackageManager().resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
            return r != null && r.activityInfo != null && getPackageName().equals(r.activityInfo.packageName);
        }
        @JavascriptInterface public void openLauncherSettings() {
            ui.post(() -> {
                if (!tryStart(new Intent(Settings.ACTION_HOME_SETTINGS)))
                    tryStart(new Intent(Settings.ACTION_SETTINGS));
            });
        }
        @JavascriptInterface public void openSettings() { ui.post(() -> tryStart(new Intent(Settings.ACTION_SETTINGS))); }

        // ── Lecture vidéo native (signage.js) ──
        @JavascriptInterface public boolean nativeVideo() { return true; }
        @JavascriptInterface public void videoPlay(String id, String url, boolean loop, boolean muted, int x, int y, int w, int h, String fit) {
            ui.post(() -> { if (video != null) video.play(id, url, loop, muted, x, y, w, h, fit); });
        }
        @JavascriptInterface public void videoStop() { ui.post(() -> { if (video != null) video.stop(false); }); }
        /** Copie locale anticipée des vidéos de la playlist (démarrage instantané). */
        @JavascriptInterface public void videoPrefetch(String url) { VideoCache.prefetch(MainActivity.this, url); }

        // ── Lumières DMX (signage.js) ──
        /** Scène JSON {"canal":valeur,…}, fondu en millisecondes. */
        @JavascriptInterface public void dmxSet(String json, int fadeMs) { if (dmx != null) dmx.set(json, fadeMs); }
        @JavascriptInterface public String dmxStatus() { return dmx != null ? dmx.status() : "indisponible"; }
        // Ruban LED Bluetooth (menu de la box)
        @JavascriptInterface public String bleStatus() { return dmx != null ? dmx.stripStatus() : "indisponible"; }
        @JavascriptInterface public boolean bleConnected() { return dmx != null && dmx.stripConnected(); }
        @JavascriptInterface public void bleConnect() { if (dmx != null) dmx.stripConnect(); }
        @JavascriptInterface public void bleTest() { if (dmx != null) dmx.stripTest(); }
        @JavascriptInterface public void openBluetoothSettings() {
            ui.post(() -> { if (!tryStart(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) tryStart(new Intent(Settings.ACTION_SETTINGS)); });
        }
        @JavascriptInterface public void openLocationSettings() {
            ui.post(() -> { if (!tryStart(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))) tryStart(new Intent(Settings.ACTION_SETTINGS)); });
        }

        // ── Commandes à distance (admin → Monitoring) ──
        /** Redémarre complètement l'appli (nouveau processus). */
        @JavascriptInterface public void appRestart() {
            ui.post(() -> {
                try {
                    Intent i = new Intent(MainActivity.this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    int fl = android.app.PendingIntent.FLAG_CANCEL_CURRENT | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
                    android.app.PendingIntent pi = android.app.PendingIntent.getActivity(MainActivity.this, 4242, i, fl);
                    android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
                    am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 1500, pi);
                } catch (Throwable t) { rebuild(); return; }
                finishAffinity();
                ui.postDelayed(() -> System.exit(0), 300);
            });
        }
        /** Redémarrage du boîtier : seulement si l'appli est « propriétaire de l'appareil » (sinon Android l'interdit) → à défaut, redémarre l'appli. */
        @JavascriptInterface public void reboot() {
            try {
                android.app.admin.DevicePolicyManager dpm = (android.app.admin.DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (Build.VERSION.SDK_INT >= 24 && dpm != null && dpm.isDeviceOwnerApp(getPackageName())) {
                    dpm.reboot(new android.content.ComponentName(MainActivity.this, BootReceiver.class));
                    return;
                }
            } catch (Throwable ignored) {}
            // Boîtier rooté : vrai redémarrage, propre (écriture des réglages sur disque avant)
            new Thread(() -> {
                if (Root.available()) Root.spawn("sync; sleep 2; svc power reboot || reboot");
                else appRestart();
            }).start();
        }
        /** Mise à jour lancée à distance : silencieuse si possible, sinon proposée dans le menu. */
        @JavascriptInterface public void updateNow() { Updater.run(MainActivity.this, false, null); }

        // ── Mises à jour (menu) ──
        @JavascriptInterface public String updateInfo() {
            try {
                return new org.json.JSONObject()
                    .put("current", BuildConfig.VERSION_NAME)
                    .put("latest", prefs.getString("latest_version", ""))
                    .put("newer", prefs.getInt("latest_code", 0) > BuildConfig.VERSION_CODE)
                    .put("pending", prefs.getBoolean("update_pending", false))
                    .put("error", prefs.getString("update_error", ""))
                    .toString();
            } catch (Throwable t) { return "{}"; }
        }
        @JavascriptInterface public void checkUpdate() {
            Updater.run(MainActivity.this, true, (state, detail) -> ui.post(() -> {
                if (web != null) web.evaluateJavascript("window.onUpdateState&&onUpdateState(" + JSONObject.quote(state) + "," + JSONObject.quote(detail) + ")", null);
            }));
        }
        /** Autorisation « Installer des applis inconnues » (Android 8+), nécessaire aux mises à jour. */
        @JavascriptInterface public boolean updatesOk() {
            return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
        }
        @JavascriptInterface public void openUpdatesPermission() {
            ui.post(() -> {
                if (Build.VERSION.SDK_INT >= 26 && !tryStart(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))))
                    tryStart(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            });
        }
    }

    /** Première adresse IPv4 locale (Wi-Fi ou câble), « ? » si aucune. */
    static String localIp() {
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
            }
        } catch (Throwable ignored) {}
        return "?";
    }

    private static String read(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    private boolean tryStart(Intent i) {
        try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); return true; }
        catch (ActivityNotFoundException | SecurityException e) { return false; }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 77 && dmx != null) dmx.stripConnect();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacks(updateTick);
        if (video != null) video.stop(false);
        if (dmx != null) dmx.destroy();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
