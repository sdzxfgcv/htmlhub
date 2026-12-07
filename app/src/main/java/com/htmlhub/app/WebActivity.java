package com.htmlhub.app;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.WebResourceErrorCompat;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewClientCompat;

import com.google.android.material.appbar.MaterialToolbar;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 通用本地 HTML 浏览器。
 *
 * 页面来源：
 * - 内置：https://appassets.androidplatform.net/assets/web/xxx.html
 * - 导入：https://appassets.androidplatform.net/local/xxx.html
 *
 * 两种来源都走 WebViewAssetLoader 的虚拟域名，避免 file:// 下的 fetch / ESM / CORS 限制；
 * HTML 响应会被插入一行 /assets/web/_hub_shim.js，把页面里的跨域 fetch / XHR 转到原生 OkHttp。
 */
public class WebActivity extends AppCompatActivity {

    public static final String EXTRA_FILE = "extra_file";
    public static final String EXTRA_TITLE = "extra_title";
    public static final String EXTRA_SOURCE = "extra_source";

    private static final String TAG = "HTMLHub";
    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE_URL = "https://" + HOST + "/assets/web/";
    private static final String LOCAL_URL = "https://" + HOST + "/local/";
    private static final int MAX_BODY = 8 * 1024 * 1024;

    /** 注入到每个页面的第一行脚本（外链，不破坏 HTML 结构）。 */
    private static final String SHIM_TAG =
            "<script src=\"/assets/web/_hub_shim.js\" charset=\"utf-8\"></script>";

    private WebView webView;
    private ProgressBar progress;
    private WebViewAssetLoader assetLoader;
    private OkHttpClient http;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean errorShown = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_web);

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            String title = getIntent().getStringExtra(EXTRA_TITLE);
            if (title != null && !title.isEmpty()) getSupportActionBar().setTitle(title);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        progress = findViewById(R.id.progress);
        webView = findViewById(R.id.webview);

        http = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(45, TimeUnit.SECONDS)
                .followRedirects(true)
                .retryOnConnectionFailure(true)
                .cookieJar(new WebCookieJar())
                .build();

        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/",
                        new ShimPathHandler(new WebViewAssetLoader.AssetsPathHandler(this)))
                .addPathHandler("/local/",
                        new ShimPathHandler(new LocalPathHandler()))
                .build();

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setLoadsImagesAutomatically(true);
        s.setBlockNetworkImage(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " HTMLHub/1.4");

        webView.addJavascriptInterface(new Bridge(), "Android");

        webView.setWebViewClient(new WebViewClientCompat() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse resp = assetLoader.shouldInterceptRequest(request.getUrl());
                if (resp == null && request.isForMainFrame()) {
                    Log.w(TAG, "intercept miss: " + request.getUrl());
                }
                return resp;
            }

            @Override
            public boolean shouldOverrideUrlLoading(@NonNull WebView view, @NonNull WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (HOST.equals(uri.getHost())) return false;
                openExternal(uri);
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (url != null && !url.startsWith("data:")) errorShown = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                if (url == null || url.startsWith("data:")) return;
                view.evaluateJavascript(
                        "(function(){try{var b=document.body;if(!b)return -1;return b.innerText.trim().length;}catch(e){return -2;}})()",
                        value -> {
                            if ("0".equals(value)) {
                                Toast.makeText(WebActivity.this, R.string.page_blank_hint,
                                        Toast.LENGTH_LONG).show();
                            }
                        });
            }

            @Override
            public void onReceivedError(@NonNull WebView view, @NonNull WebResourceRequest request,
                                        @NonNull WebResourceErrorCompat error) {
                Log.e(TAG, "onReceivedError " + request.getUrl() + " -> "
                        + error.getErrorCode() + " " + error.getDescription());
                if (request.isForMainFrame()) {
                    showErrorPage(request.getUrl().toString(),
                            error.getErrorCode() + " · " + error.getDescription());
                }
            }

            @Override
            public void onReceivedHttpError(@NonNull WebView view, @NonNull WebResourceRequest request,
                                            @NonNull WebResourceResponse errorResponse) {
                Log.e(TAG, "onReceivedHttpError " + request.getUrl() + " -> "
                        + errorResponse.getStatusCode());
                if (request.isForMainFrame()) {
                    showErrorPage(request.getUrl().toString(),
                            "HTTP " + errorResponse.getStatusCode() + " " + errorResponse.getReasonPhrase());
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }

            @Override
            public boolean onConsoleMessage(@NonNull ConsoleMessage msg) {
                Log.w(TAG, "console " + msg.message() + " @ " + msg.sourceId() + ":" + msg.lineNumber());
                return true;
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView != null && webView.canGoBack()) webView.goBack();
                else finish();
            }
        });

        int source = getIntent().getIntExtra(EXTRA_SOURCE, Page.SRC_ASSETS);
        String file = getIntent().getStringExtra(EXTRA_FILE);
        if (file == null || file.isEmpty()) file = "index.html";
        String url = (source == Page.SRC_LOCAL) ? LOCAL_URL + file : BASE_URL + file;
        Log.i(TAG, "load " + url);
        webView.loadUrl(url);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_web, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_refresh) {
            errorShown = false;
            webView.reload();
            return true;
        }
        if (id == R.id.action_browser) {
            String url = webView.getUrl();
            if (url != null) openExternal(Uri.parse(url));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void openExternal(Uri uri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, getString(R.string.no_app_handle, uri.toString()), Toast.LENGTH_SHORT).show();
        }
    }

    private void showErrorPage(String url, String detail) {
        if (errorShown || webView == null) return;
        errorShown = true;
        progress.setVisibility(View.GONE);
        String html = "<!doctype html><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<body style=\"margin:0;background:#0f1116;color:#f2f4f8;"
                + "font-family:-apple-system,'PingFang SC','Noto Sans SC',sans-serif;padding:24px\">"
                + "<h3 style=\"color:#f87171;margin:8px 0 16px;font-size:18px\">页面没能打开</h3>"
                + "<div style=\"font-size:12px;color:#9aa3b2;margin-bottom:8px\">地址</div>"
                + "<div style=\"font-size:13px;word-break:break-all;color:#cbd5e1;margin-bottom:16px\">"
                + esc(url) + "</div>"
                + "<div style=\"font-size:12px;color:#9aa3b2;margin-bottom:8px\">原因</div>"
                + "<div style=\"font-size:13px;word-break:break-all;color:#cbd5e1\">"
                + esc(detail) + "</div>"
                + "<div style=\"margin-top:24px;font-size:12px;color:#64748b;line-height:1.8\">"
                + "可以试试：返回首页重新导入 / 右上角菜单刷新 / 用浏览器打开对照</div>"
                + "</body>";
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    @Override
    protected void onDestroy() {
        if (main != null) main.removeCallbacksAndMessages(null);
        if (webView != null) {
            webView.setWebChromeClient(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    /* ------------------------------------------------------------------ */
    /* 本地文件 → /local/                                                   */
    /* ------------------------------------------------------------------ */

    private class LocalPathHandler implements WebViewAssetLoader.PathHandler {
        @Nullable
        @Override
        public WebResourceResponse handle(@NonNull String path) {
            if (path.isEmpty() || path.endsWith("/")) return null;
            try {
                File root = LocalStore.root(WebActivity.this);
                File f = new File(root, path);

                String rootPath = root.getCanonicalPath();
                String filePath = f.getCanonicalPath();
                boolean inside = filePath.equals(rootPath) || filePath.startsWith(rootPath + File.separator);
                if (!inside) return null;

                if (!f.isFile()) {
                    String decoded = Uri.decode(path);
                    if (!decoded.equals(path)) {
                        f = new File(root, decoded);
                        filePath = f.getCanonicalPath();
                        inside = filePath.equals(rootPath) || filePath.startsWith(rootPath + File.separator);
                        if (!inside) return null;
                    }
                }
                if (!f.isFile()) {
                    // 兜底：按文件名在导入目录里找（应对子目录 / 编码差异）
                    String name = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
                    f = findByName(root, Uri.decode(name), 0);
                }
                if (f == null || !f.isFile()) {
                    Log.w(TAG, "local miss: " + path);
                    return null;
                }

                String name = f.getName().toLowerCase(Locale.ROOT);
                String mime = mimeOf(name);
                boolean textual = mime.startsWith("text/") || mime.contains("javascript")
                        || mime.contains("json") || mime.contains("xml");
                return new WebResourceResponse(mime, textual ? "UTF-8" : null,
                        200, "OK", null, new FileInputStream(f));
            } catch (Exception e) {
                Log.e(TAG, "local error " + path + " " + e);
                return null;
            }
        }
    }

    private static File findByName(File dir, String name, int depth) {
        if (depth > 6 || dir == null) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isFile() && f.getName().equalsIgnoreCase(name)) return f;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                File r = findByName(f, name, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String mimeOf(String name) {
        if (name.endsWith(".html") || name.endsWith(".htm")) return "text/html";
        if (name.endsWith(".css")) return "text/css";
        if (name.endsWith(".js") || name.endsWith(".mjs")) return "application/javascript";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".ico")) return "image/x-icon";
        if (name.endsWith(".woff2")) return "font/woff2";
        if (name.endsWith(".woff")) return "font/woff";
        if (name.endsWith(".ttf")) return "font/ttf";
        if (name.endsWith(".otf")) return "font/otf";
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".webm")) return "video/webm";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    /* ------------------------------------------------------------------ */
    /* HTML 响应处理：注入 shim + 编码归一                                   */
    /* ------------------------------------------------------------------ */

    private class ShimPathHandler implements WebViewAssetLoader.PathHandler {
        private final WebViewAssetLoader.PathHandler inner;

        ShimPathHandler(WebViewAssetLoader.PathHandler inner) {
            this.inner = inner;
        }

        @Nullable
        @Override
        public WebResourceResponse handle(@NonNull String path) {
            WebResourceResponse resp = inner.handle(path);
            if (resp == null) return null;

            String lower = path.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".html") && !lower.endsWith(".htm")) return resp;

            byte[] raw;
            try {
                raw = readAllBytes(resp.getData());
            } catch (Exception e) {
                Log.e(TAG, "read html failed " + path, e);
                return resp;
            }
            if (raw.length == 0) {
                Log.w(TAG, "empty html " + path);
                return resp;
            }
            try {
                String html = decodeHtml(raw);
                String injected = injectHead(html, SHIM_TAG);
                byte[] out = injected.getBytes(StandardCharsets.UTF_8);
                int status = resp.getStatusCode() > 0 ? resp.getStatusCode() : 200;
                return new WebResourceResponse("text/html", "UTF-8",
                        status, "OK", null, new ByteArrayInputStream(out));
            } catch (Exception e) {
                Log.e(TAG, "inject failed " + path, e);
                return new WebResourceResponse("text/html", "UTF-8",
                        200, "OK", null, new ByteArrayInputStream(raw));
            }
        }
    }

    /** 按 meta charset 解码，统一转成 UTF-8（兼容 GBK 老页面）。 */
    private static String decodeHtml(byte[] raw) {
        Charset cs = StandardCharsets.UTF_8;
        try {
            int len = Math.min(raw.length, 4096);
            String head = new String(raw, 0, len, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
            if (head.contains("gb2312") || head.contains("gbk") || head.contains("gb18030")) {
                cs = Charset.forName("GBK");
            } else if (head.contains("big5")) {
                cs = Charset.forName("Big5");
            }
        } catch (Exception ignored) {
        }
        return new String(raw, cs);
    }

    private static String injectHead(String html, String tag) {
        if (html == null) return tag;
        String lower = html.toLowerCase(Locale.ROOT);
        int headIdx = lower.indexOf("<head");
        if (headIdx >= 0) {
            int end = lower.indexOf('>', headIdx);
            if (end > 0) return html.substring(0, end + 1) + tag + html.substring(end + 1);
        }
        int htmlIdx = lower.indexOf("<html");
        if (htmlIdx >= 0) {
            int end = lower.indexOf('>', htmlIdx);
            if (end > 0) return html.substring(0, end + 1) + tag + html.substring(end + 1);
        }
        return tag + html;
    }

    private String readAssetText(String path) throws IOException {
        try (InputStream in = getAssets().open(path)) {
            return new String(readAllBytes(in), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    /* ------------------------------------------------------------------ */
    /* 网络桥：页面 JS <-> 原生 OkHttp                                       */
    /* ------------------------------------------------------------------ */

    private void postResult(final String id, final boolean ok, final int status,
                            final String headersJson, final String body, final String err) {
        String js = "__hubHttpCb("
                + JSONObject.quote(id == null ? "" : id) + ","
                + (ok ? "true" : "false") + ","
                + status + ","
                + JSONObject.quote(headersJson == null ? "{}" : headersJson) + ","
                + JSONObject.quote(body == null ? "" : body) + ","
                + JSONObject.quote(err == null ? "" : err) + ")";
        main.post(() -> {
            WebView w = webView;
            if (w != null) {
                try {
                    w.evaluateJavascript(js, null);
                } catch (Exception ignored) {
                }
            }
        });
    }

    public class Bridge {

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(() -> Toast.makeText(WebActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void openPage(final String file) {
            runOnUiThread(() -> {
                if (webView != null) webView.loadUrl(BASE_URL + file);
            });
        }

        @JavascriptInterface
        public void close() {
            runOnUiThread(WebActivity.this::finish);
        }

        @JavascriptInterface
        public String appVersion() {
            return "1.4";
        }

        @JavascriptInterface
        public void request(final String id, final String url, final String method,
                            final String headersJson, final String body) {
            HttpUrl parsed = HttpUrl.parse(url == null ? "" : url);
            if (parsed == null) {
                postResult(id, false, 0, "{}", "", "无效地址：" + url);
                return;
            }
            String m = (method == null || method.isEmpty())
                    ? "GET" : method.toUpperCase(Locale.ROOT);

            Request.Builder rb = new Request.Builder()
                    .url(parsed)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android) HTMLHub/1.4");

            String contentType = "application/json; charset=utf-8";
            try {
                if (headersJson != null && !headersJson.isEmpty()) {
                    JSONObject h = new JSONObject(headersJson);
                    Iterator<String> keys = h.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        String v = h.optString(k, "");
                        if ("content-type".equalsIgnoreCase(k)) contentType = v;
                        try {
                            rb.header(k, v);
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            RequestBody reqBody = null;
            if (!"GET".equals(m) && !"HEAD".equals(m)) {
                MediaType mt = MediaType.parse(contentType);
                reqBody = RequestBody.create(mt, body == null ? "" : body);
            }
            try {
                rb.method(m, reqBody);
            } catch (Exception e) {
                postResult(id, false, 0, "{}", "", "不支持的方法：" + m);
                return;
            }

            try {
                http.newCall(rb.build()).enqueue(new Callback() {
                    @Override
                    public void onFailure(@NonNull Call call, @NonNull IOException e) {
                        postResult(id, false, 0, "{}", "",
                                e.getMessage() == null ? "网络错误" : e.getMessage());
                    }

                    @Override
                    public void onResponse(@NonNull Call call, @NonNull Response response) {
                        try {
                            String text = response.body() == null ? "" : response.body().string();
                            if (text.length() > MAX_BODY) text = text.substring(0, MAX_BODY);
                            JSONObject h = new JSONObject();
                            String ct = response.header("Content-Type");
                            if (ct != null) h.put("content-type", ct);
                            postResult(id, true, response.code(), h.toString(), text, "");
                        } catch (Exception e) {
                            postResult(id, false, response.code(), "{}", "",
                                    String.valueOf(e.getMessage()));
                        } finally {
                            if (response.body() != null) response.body().close();
                        }
                    }
                });
            } catch (Exception e) {
                postResult(id, false, 0, "{}", "", "网络错误");
            }
        }
    }

    static class WebCookieJar implements CookieJar {
        private final CookieManager cm = CookieManager.getInstance();

        @Override
        public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
            if (cookies == null) return;
            for (Cookie c : cookies) {
                try {
                    cm.setCookie(url.toString(), c.toString());
                } catch (Exception ignored) {
                }
            }
            cm.flush();
        }

        @Override
        public List<Cookie> loadForRequest(HttpUrl url) {
            List<Cookie> out = new ArrayList<>();
            try {
                String raw = cm.getCookie(url.toString());
                if (raw == null || raw.isEmpty()) return out;
                for (String part : raw.split(";")) {
                    Cookie c = Cookie.parse(url, part.trim());
                    if (c != null) out.add(c);
                }
            } catch (Exception ignored) {
            }
            return out;
        }
    }
}
