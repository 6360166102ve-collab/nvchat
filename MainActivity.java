package com.nvchat.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hosts the chat UI (assets/index.html) in a WebView.
 * Network calls to NVIDIA are made natively (no browser CORS limits) and
 * streamed back to the page line by line.
 */
public class MainActivity extends Activity {

    private WebView web;
    private final Map<String, HttpURLConnection> active = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(Color.TRANSPARENT);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                String scheme = u.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, u));
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                return false;
            }
        });

        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        if (web != null) {
            web.evaluateJavascript("window.__back ? window.__back() : false", value -> {
                if (!"true".equals(value)) {
                    MainActivity.super.onBackPressed();
                }
            });
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        for (HttpURLConnection c : active.values()) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        if (web != null) {
            web.destroy();
        }
        super.onDestroy();
    }

    private void emit(String id, String type, int code, String data) {
        final String js = "window.__native(" + JSONObject.quote(id) + "," + JSONObject.quote(type)
                + "," + code + "," + JSONObject.quote(data == null ? "" : data) + ")";
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(js, null);
            }
        });
    }

    private void run(String id, String method, String url, String key, String body, boolean stream) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            active.put(id, c);
            c.setRequestMethod(method);
            c.setConnectTimeout(20000);
            c.setReadTimeout(180000);
            if (key != null && !key.isEmpty()) {
                c.setRequestProperty("Authorization", "Bearer " + key);
            }
            c.setRequestProperty("Accept", stream ? "text/event-stream" : "application/json");
            if (body != null && !body.isEmpty()) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body.getBytes("UTF-8"));
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) {
                emit(id, "body", code, "");
                emit(id, "end", code, "");
                return;
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            if (stream && code < 400) {
                String line;
                while ((line = r.readLine()) != null) {
                    emit(id, "line", code, line);
                }
                emit(id, "end", code, "");
            } else {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
                emit(id, "body", code, sb.toString());
                emit(id, "end", code, "");
            }
        } catch (Exception e) {
            emit(id, "error", 0, String.valueOf(e.getMessage()));
        } finally {
            active.remove(id);
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private class Bridge {
        @JavascriptInterface
        public void request(final String id, final String method, final String url,
                            final String key, final String body, final boolean stream) {
            if (url == null || !url.startsWith("https://")) {
                emit(id, "error", 0, "Only https:// URLs are allowed");
                return;
            }
            pool.execute(() -> run(id, method, url, key, body, stream));
        }

        @JavascriptInterface
        public void cancel(String id) {
            HttpURLConnection c = active.get(id);
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }

        @JavascriptInterface
        public void copy(final String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("NV Chat", text));
                    Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void share(final String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "Share"));
            });
        }
    }
}
