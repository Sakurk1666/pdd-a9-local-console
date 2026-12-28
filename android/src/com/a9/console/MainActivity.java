package com.a9.console;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.widget.Toast;
import android.webkit.JavascriptInterface;
import android.os.Looper;
import android.util.Log;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;

/** Full-screen WebView wrapper around the local console; the service keeps running in background. */
public class MainActivity extends Activity {
    static final String URL = "http://127.0.0.1:8080/";
    WebView webView;
    final Handler handler = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setBackgroundDrawableResource(android.R.color.black);

        Intent svc = new Intent(this, A9Service.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
            }
        }
        if (Build.VERSION.SDK_INT < 29) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 8);
            }
        }

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0B0D10);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i("A9Web", m.message() + " @" + m.sourceId() + ":" + m.lineNumber());
                return true;
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) scheduleReload();
            }
        });
        webView.addJavascriptInterface(this, "A9Native");
        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            String name = url == null ? "" : url;
            int q = name.indexOf('?');
            if (q >= 0) name = name.substring(0, q);
            int slash = name.lastIndexOf('/');
            if (slash >= 0) name = name.substring(slash + 1);
            try { name = java.net.URLDecoder.decode(name, "UTF-8"); } catch (Exception ignored) {}
            final String msg = saveToDownloads(name);
            runOnUiThread(new Runnable() {
                @Override public void run() { Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show(); }
            });
        });
        setContentView(webView);
        loadWithRetry();
    }

    /** Called from the page's download button; files already live in Download/A9Console on Android 10+. */
    @JavascriptInterface
    public String saveToDownloads(String name) {
        Log.i("A9Cam", "saveToDownloads called: " + name);
        if (name == null || name.isEmpty()) return "文件名为空";
        try {
            PublicStore.Item it = PublicStore.find(this, name);
            if (it == null) {
                File f = new File(new File(getFilesDir(), "recordings"), name);
                String mime = "video/x-motion-jpeg";
                if (!f.isFile()) {
                    f = new File(new File(getFilesDir(), "snapshots"), name);
                    mime = "image/jpeg";
                }
                if (f.isFile()) it = PublicStore.copyFile(this, f, name, mime);
            }
            if (it == null) return "找不到文件：" + name;
            return "已保存到 手机存储/" + PublicStore.DISPLAY_DIR + "/" + name;
        } catch (Exception e) {
            return "保存失败：" + e.getMessage();
        }
    }

    void loadWithRetry() {
        if (webView != null) webView.loadUrl(URL);
    }

    void scheduleReload() {
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (webView != null) webView.loadUrl(URL);
            }
        }, 800);
    }

    @Override public void onBackPressed() {
        // keep streaming in the background instead of closing the app
        moveTaskToBack(true);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        try { if (webView != null) webView.destroy(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
