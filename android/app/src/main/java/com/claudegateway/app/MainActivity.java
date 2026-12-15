package com.claudegateway.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.claudegateway.core.Util;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Single-WebView shell around the local dashboard, plus SAF import/export for files. */
public final class MainActivity extends Activity {
    private static final int REQ_SAVE = 1001;
    private static final int REQ_OPEN = 1002;
    private static final int REQ_NOTIFY = 2001;
    private static final int MAX_FILE = 8 * 1024 * 1024;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private boolean loaded;
    private int port = -1;
    private int attempts;
    private String pendingSave;
    private String pendingName;
    private String pendingMime;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xff141414);
        web = new WebView(this);
        web.setBackgroundColor(0xff141414);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setSaveFormData(false);
        s.setGeolocationEnabled(false);
        s.setUserAgentString(s.getUserAgentString() + " ClaudeGatewayApp/" + Util.VERSION);
        web.addJavascriptInterface(new Bridge(), "AndroidFiles");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return route(req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return route(Uri.parse(url));
            }
        });
        setContentView(web, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        askNotifications();
        startGateway();
    }

    private boolean route(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("javascript".equals(scheme) || "data".equals(scheme) || "about".equals(scheme)) return false;
        if ("http".equals(scheme) || "https".equals(scheme)) {
            String host = uri.getHost() == null ? "" : uri.getHost();
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) return false;
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception ignored) {}
            return true;
        }
        return true;
    }

    private void startGateway() {
        attempts = 0;
        loaded = false;
        Intent i = new Intent(this, GatewayService.class);
        startForegroundService(i);
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkReady();
            }
        }, 250);
    }

    private void checkReady() {
        if (GatewayService.isUp()) {
            int p = GatewayService.activePort();
            if (!loaded || p != port) {
                port = p;
                loaded = true;
                web.loadUrl("http://127.0.0.1:" + port + "/");
            }
            return;
        }
        if (++attempts > 80) {
            showStartError();
            return;
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkReady();
            }
        }, 250);
    }

    private void showStartError() {
        String msg = GatewayService.lastError();
        if (msg == null || msg.isEmpty()) msg = "تعذر تشغيل البوابة المحلية.";
        String html = "<!doctype html><html lang=\"ar\" dir=\"rtl\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<style>body{background:#141414;color:#eee;font-family:sans-serif;padding:24px;line-height:1.7}"
                + "a{color:#e8906b;font-weight:bold}h2{margin:0 0 12px}</style></head><body>"
                + "<h2>Claude Gateway</h2><p>" + escapeHtml(msg) + "</p>"
                + "<p><a href=\"javascript:AndroidFiles.retry()\">إعادة المحاولة</a></p></body></html>";
        web.loadDataWithBaseURL("http://127.0.0.1/", html, "text/html", "utf-8", null);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            try {
                web.removeJavascriptInterface("AndroidFiles");
                web.destroy();
            } catch (Exception ignored) {}
            web = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SAVE && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            String text = pendingSave;
            pendingSave = null;
            if (uri != null && text != null) {
                try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IllegalStateException("no stream");
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    toast("تم حفظ الملف");
                } catch (Exception e) {
                    toast("تعذر حفظ الملف");
                }
            }
            return;
        }
        if (requestCode == REQ_OPEN && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IllegalStateException("no stream");
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    if (buf.size() + n > MAX_FILE) throw new IllegalStateException("too large");
                    buf.write(b, 0, n);
                }
                final String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                final WebView w = web;
                if (w != null) {
                    w.evaluateJavascript("window.gwImport&&window.gwImport(" + JSONObject.quote(text) + ");", null);
                }
            } catch (Exception e) {
                toast("تعذر قراءة الملف");
            }
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** JS bridge used only by the local dashboard; it has no access to secrets or config. */
    private final class Bridge {
        @JavascriptInterface
        public boolean available() {
            return true;
        }

        @JavascriptInterface
        public void retry() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startGateway();
                }
            });
        }

        @JavascriptInterface
        public void save(final String name, final String mime, final String text) {
            if (text == null) return;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pendingSave = text;
                    pendingName = cleanName(name);
                    String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
                    if (!"application/json".equals(m) && !"text/csv".equals(m) && !"text/plain".equals(m)) {
                        m = "application/octet-stream";
                    }
                    pendingMime = m;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(pendingMime);
                    i.putExtra(Intent.EXTRA_TITLE, pendingName);
                    try {
                        startActivityForResult(i, REQ_SAVE);
                    } catch (Exception e) {
                        pendingSave = null;
                        toast("لا يوجد تطبيق لحفظ الملفات");
                    }
                }
            });
        }

        @JavascriptInterface
        public void pickImport() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain"});
                    try {
                        startActivityForResult(i, REQ_OPEN);
                    } catch (Exception e) {
                        toast("لا يوجد تطبيق لاختيار الملفات");
                    }
                }
            });
        }

        @JavascriptInterface
        public void toast(final String s) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.toast(s == null ? "" : s);
                }
            });
        }
    }

    private static String cleanName(String name) {
        String n = name == null || name.trim().isEmpty() ? "claude-gateway.json" : name.trim();
        n = n.replace("\\", "-").replace("/", "-").replace("..", ".");
        if (n.length() > 80) n = n.substring(0, 80);
        return n;
    }
}
