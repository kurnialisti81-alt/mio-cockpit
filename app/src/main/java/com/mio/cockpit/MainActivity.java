package com.mio.cockpit;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private WebView webView;
    private static final int LOCATION_PERMISSION_REQUEST = 1001;

    // GPS native: kecepatan Doppler langsung dari LocationManager (WebView tidak membawa kecepatan)
    private volatile boolean wantLocation = false;
    private boolean registered = false;

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(@NonNull Location l) { sendLocation(l); }

        @Override
        public void onProviderEnabled(@NonNull String provider) { sendGpsState(provider, "enabled"); }

        @Override
        public void onProviderDisabled(@NonNull String provider) { sendGpsState(provider, "disabled"); }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) { }
    };

    // Diagnostik: jumlah satelit terpakai/terlihat
    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(@NonNull GnssStatus status) {
            int total = status.getSatelliteCount();
            int used = 0;
            for (int i = 0; i < total; i++) {
                if (status.usedInFix(i)) used++;
            }
            sendDiag("sat", used + "/" + total);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Keep screen on by default
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        webView.setWebViewClient(new WebViewClient());

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                // Auto-grant location to our own page
                callback.invoke(origin, true, false);
            }
        });

        // Native bridge for wake lock (window.AndroidBridge)
        webView.addJavascriptInterface(new NativeBridge(this), "AndroidBridge");

        // Request runtime location permission
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                },
                LOCATION_PERMISSION_REQUEST);
        }

        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == LOCATION_PERMISSION_REQUEST && webView != null) {
            webView.reload();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (wantLocation) registerLocation();
    }

    @Override
    protected void onPause() {
        super.onPause();
        unregisterLocation();
    }

    @Override
    protected void onDestroy() {
        wantLocation = false;
        unregisterLocation();
        super.onDestroy();
    }

    private boolean hasPermission(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    // Dipanggil dari JS (thread latar belakang). Hasil: ok | disabled | coarse | denied
    String startNativeLocation() {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            return hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ? "coarse" : "denied";
        }
        wantLocation = true;
        runOnUiThread(this::registerLocation);
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        boolean on = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        return on ? "ok" : "disabled";
    }

    void stopNativeLocation() {
        wantLocation = false;
        runOnUiThread(this::unregisterLocation);
    }

    @SuppressLint("MissingPermission")
    private void registerLocation() {
        unregisterLocation();
        if (!wantLocation || !hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return;
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) return;
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f,
                    locationListener, Looper.getMainLooper());
            registered = true;
            sendDiag("reg", "ok");
        } catch (SecurityException | IllegalArgumentException e) {
            registered = false;
            sendDiag("reg", "gagal");
            return;
        }
        try {
            lm.registerGnssStatusCallback(gnssCallback, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException ignored) {
            sendDiag("sat", "n/a");
        }
    }

    private void unregisterLocation() {
        if (!registered) return;
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm != null) {
            try { lm.removeUpdates(locationListener); } catch (RuntimeException ignored) { }
            try { lm.unregisterGnssStatusCallback(gnssCallback); } catch (RuntimeException ignored) { }
        }
        registered = false;
    }

    private void sendLocation(Location l) {
        if (webView == null) return;
        long timestamp = System.currentTimeMillis();
        float speed = l.hasSpeed() ? l.getSpeed() : -1f;
        float accuracy = l.hasAccuracy() ? l.getAccuracy() : 9999f;
        String js = String.format(Locale.US,
                "window.onNativeLocation&&window.onNativeLocation(%.7f,%.7f,%.3f,%.1f,%d)",
                l.getLatitude(), l.getLongitude(), speed, accuracy, timestamp);
        webView.evaluateJavascript(js, null);
    }

    private void sendDiag(String key, String value) {
        if (webView == null) return;
        webView.evaluateJavascript(
                "window.onNativeDiag&&window.onNativeDiag('" + key + "','" + value + "')", null);
    }

    private void sendGpsState(String provider, String state) {
        if (webView == null || !LocationManager.GPS_PROVIDER.equals(provider)) return;
        webView.evaluateJavascript(
                "window.onNativeGpsState&&window.onNativeGpsState('" + state + "')", null);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    public static class NativeBridge {
        private final MainActivity activity;
        NativeBridge(MainActivity a) { this.activity = a; }

        @JavascriptInterface
        public void setKeepScreenOn(final boolean keepOn) {
            activity.runOnUiThread(() -> {
                if (keepOn) {
                    activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @JavascriptInterface
        public String startLocation() { return activity.startNativeLocation(); }

        @JavascriptInterface
        public void stopLocation() { activity.stopNativeLocation(); }

        @JavascriptInterface
        public String getPlatform() { return "android"; }

        @JavascriptInterface
        public String getVersion() { return "1.2.0"; }
    }
}