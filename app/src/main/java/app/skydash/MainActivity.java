package app.skydash;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.provider.Settings;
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

import org.json.JSONObject;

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
    private static final String SKYLIGHT_PACKAGE = "com.skylight";
    private static final long FIRST_CHECK_MS = 60_000, CHECK_EVERY_MS = 6 * 60 * 60_000L, TRIAL_WAIT_MS = 120_000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private WebView web;
    private Store store;
    private Updater updater;
    private String manifestUrl;

    // ---- Wi-Fi: what the Settings screen shows (the network itself is chosen in Android's own Wi-Fi panel) ----
    private static final int ASK_LOCATION = 42;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netWatch;
    private volatile boolean online, onWifi;
    private volatile String ssid;
    private volatile Integer rssi;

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
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        watchNetwork();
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
        @JavascriptInterface public String wifiStatus() { return wifiJson(); }
        @JavascriptInterface public void openWifiSettings() { ui.post(MainActivity.this::openWifiPanel); }
        @JavascriptInterface public void requestLocation() { ui.post(MainActivity.this::askLocation); }
        @JavascriptInterface public boolean hasSkylight() { return getPackageManager().getLaunchIntentForPackage(SKYLIGHT_PACKAGE) != null; }
        @JavascriptInterface public void openSkylight() { ui.post(MainActivity.this::launchSkylightApp); }
        @JavascriptInterface public void openHomeSettings() { ui.post(MainActivity.this::openDefaultHomeSettings); }
    }

    // ---------------- Wi-Fi ----------------
    /** Follows the connection; on Android 12+ the network name only comes with location access, through this callback. */
    private void watchNetwork() {
        if (cm == null) return;
        if (netWatch != null) { try { cm.unregisterNetworkCallback(netWatch); } catch (Exception ignored) { } }
        netWatch = Build.VERSION.SDK_INT >= 31
                ? new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { noteCaps(c); }
            @Override public void onLost(Network n) { noteLost(); }
        }
                : new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { noteCaps(c); }
            @Override public void onLost(Network n) { noteLost(); }
        };
        try { cm.registerDefaultNetworkCallback(netWatch); } catch (Exception e) { netWatch = null; }
    }
    private void noteCaps(NetworkCapabilities c) {
        online = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        onWifi = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        WifiInfo info = null;
        if (onWifi) {
            if (Build.VERSION.SDK_INT >= 31 && c.getTransportInfo() instanceof WifiInfo) info = (WifiInfo) c.getTransportInfo();
            else info = oldWifiInfo();
        }
        String name = info == null ? null : info.getSSID();
        if (name != null) name = name.replaceAll("^\"|\"$", "");
        ssid = (name == null || name.isEmpty() || "<unknown ssid>".equals(name)) ? null : name;
        rssi = (info == null || info.getRssi() <= -127) ? null : info.getRssi();
        tellPage();
    }
    private void noteLost() { online = false; onWifi = false; ssid = null; rssi = null; tellPage(); }
    @SuppressWarnings("deprecation")
    private WifiInfo oldWifiInfo() {
        try { WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE); return wm == null ? null : wm.getConnectionInfo(); }
        catch (Exception e) { return null; }
    }
    private boolean locationAllowed() { return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED; }
    private boolean locationOn() {
        if (Build.VERSION.SDK_INT < 28) return true;
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        return lm == null || lm.isLocationEnabled();
    }
    private String wifiJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("connected", online);
            o.put("wifi", onWifi);
            o.put("ssid", ssid == null ? JSONObject.NULL : ssid);
            o.put("rssi", rssi == null ? JSONObject.NULL : rssi);
            o.put("locationAllowed", locationAllowed());
            o.put("locationOn", locationOn());
            // asked before and Android won't show the prompt again: the page explains where to allow it instead
            o.put("locationBlocked", !locationAllowed() && getSharedPreferences("wifi", Context.MODE_PRIVATE).getBoolean("askedLocation", false)
                    && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION));
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }
    private void tellPage() { ui.post(() -> { if (web != null) web.evaluateJavascript("window.skylightWifiChanged && window.skylightWifiChanged()", null); }); }
    /** Android's own Wi-Fi panel over the dashboard (Android 10+), or the Wi-Fi settings screen on older versions. */
    private void openWifiPanel() {
        Intent i = new Intent(Build.VERSION.SDK_INT >= 29 ? Settings.Panel.ACTION_WIFI : Settings.ACTION_WIFI_SETTINGS);
        try { startActivity(i); }
        catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); } catch (Exception ignored) { } }
    }
    private void launchSkylightApp() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(SKYLIGHT_PACKAGE);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { startActivity(launch); } catch (Exception ignored) { }
        }
    }
    private void openDefaultHomeSettings() {
        try { startActivity(new Intent(Settings.ACTION_HOME_SETTINGS)); }
        catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) { } }
    }
    private void askLocation() {
        getSharedPreferences("wifi", Context.MODE_PRIVATE).edit().putBoolean("askedLocation", true).apply();
        requestPermissions(new String[] { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, ASK_LOCATION);
    }
    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == ASK_LOCATION) { watchNetwork(); tellPage(); }   // listen again so the network name comes through
    }

    // ---------------- Home screen ----------------
    /** Chosen as the tablet's Home app: Back has nowhere to go, so it does nothing. Otherwise it closes the app as before. */
    private boolean isHomeApp() {
        ResolveInfo r = getPackageManager().resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
        return r != null && r.activityInfo != null && getPackageName().equals(r.activityInfo.packageName);
    }
    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() { if (!isHomeApp()) super.onBackPressed(); }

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
    @Override protected void onResume() { super.onResume(); web.onResume(); tellPage(); }   // e.g. back from the Wi-Fi panel
    @Override protected void onPause() { web.onPause(); super.onPause(); }
    @Override protected void onDestroy() {
        if (cm != null && netWatch != null) { try { cm.unregisterNetworkCallback(netWatch); } catch (Exception ignored) { } }
        ui.removeCallbacksAndMessages(null); bg.shutdownNow(); web.destroy(); super.onDestroy();
    }
}