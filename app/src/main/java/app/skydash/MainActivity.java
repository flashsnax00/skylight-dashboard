package app.skydash;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-screen dashboard. The page is served from https://appassets.androidplatform.net/index.html so that it keeps one
 * fixed web address: settings saved by the page (localStorage) carry over from one version to the next.
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String PAGE = "https://" + HOST + "/index.html";
    private static final long FIRST_CHECK_MS = 60_000, CHECK_EVERY_MS = 6 * 60 * 60_000L, TRIAL_WAIT_MS = 120_000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private WebView web;
    private Store store;
    private Updater updater;
    private String manifestUrl;

    private final Runnable periodic = new Runnable() {
        @Override public void run() { checkNow(); ui.postDelayed(this, CHECK_EVERY_MS); }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        store = new Store(this);
        manifestUrl = getString(R.string.update_manifest_url).trim();
        updater = new Updater(store, manifestUrl, getString(R.string.update_public_key));
        store.countTrialStart();   // a trial version that keeps failing to start is dropped here

        WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/", path -> {
                if (!path.isEmpty() && !path.equals("index.html")) return null;
                try {
                    WebResourceResponse r = new WebResourceResponse("text/html", "utf-8", store.open());
                    r.setResponseHeaders(java.util.Collections.singletonMap("Cache-Control", "no-store"));
                    return r;
                } catch (Exception e) { return null; }
            })
            .build();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);   // the leave-alert chime
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        web.setBackgroundColor(0xFF111316);
        web.addJavascriptInterface(new Bridge(), "SkylightApp");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                return loader.shouldInterceptRequest(req.getUrl());
            }
            // the dashboard never navigates anywhere else; nothing else gets the bridge
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                return !HOST.equals(u.getHost());
            }
            @Override public void onPageFinished(WebView v, String url) {
                int t = store.trial();
                if (t > 0) ui.postDelayed(() -> {   // no "ready" from the new version: go back to the last good one
                    if (store.trial() == t) { store.rollback(t); web.loadUrl(PAGE); }
                }, TRIAL_WAIT_MS);
            }
        });
        setContentView(web);
        hideSystemBars();
        web.loadUrl(PAGE);
        ui.postDelayed(periodic, FIRST_CHECK_MS);
    }

    private void checkNow() {
        if (!checking.compareAndSet(false, true)) return;
        bg.execute(() -> updater.check(new Updater.Done() {
            @Override public void found(int version) {
                ui.post(() -> web.evaluateJavascript("window.skylightUpdateReady && window.skylightUpdateReady(" + version + ")", null));
            }
            @Override public void finished() {
                checking.set(false);
                ui.post(() -> web.evaluateJavascript("window.skylightUpdateStatus && window.skylightUpdateStatus()", null));
            }
        }));
    }

    /** What the page can ask of the app (window.SkylightApp). */
    private final class Bridge {
        @JavascriptInterface public String status() { return store.statusJson(BuildConfig.VERSION_NAME, manifestUrl, checking.get()); }
        @JavascriptInterface public void checkNow() { ui.post(MainActivity.this::checkNow); }
        @JavascriptInterface public void ready(int version) { store.confirm(version); }
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }
    @Override public void onWindowFocusChanged(boolean focus) { super.onWindowFocusChanged(focus); if (focus) hideSystemBars(); }
    @Override protected void onResume() { super.onResume(); web.onResume(); }
    @Override protected void onPause() { web.onPause(); super.onPause(); }
    @Override protected void onDestroy() { ui.removeCallbacksAndMessages(null); bg.shutdownNow(); web.destroy(); super.onDestroy(); }
}
