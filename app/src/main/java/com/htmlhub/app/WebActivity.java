package com.htmlhub.app;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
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
 * 通用本地 HTML 浏览器：
 * - 通过 https://appassets.androidplatform.net/assets/web/xxx.html 访问 assets，
 *   避免 file:// 协议下 fetch / ES Module / localStorage 的各种限制；
 * - 返回 HTML 时自动内联注入 _hub_shim.js，把跨域 fetch / XHR 转到原生 OkHttp，
 *   从而绕过 WebView 的 CORS 限制（原生 HTTP 不受 CORS 约束）。
 */
public class WebActivity extends AppCompatActivity {

    public static final String EXTRA_FILE = "extra_file";
    public static final String EXTRA_TITLE = "extra_title";
    public static final String EXTRA_SOURCE = "extra_source";

    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE_URL = "https://" + HOST + "/assets/web/";
    private static final int MAX_BODY = 8 * 1024 * 1024;

    private WebView webView;
    private ProgressBar progress;
    private WebViewAssetLoader assetLoader;
    private OkHttpClient http;
    private final Handler main = new Handler(Looper.getMainLooper());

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
        s.setUserAgentString(s.getUserAgentString() + " HTMLHub/1.2");

        webView.addJavascriptInterface(new Bridge(), "Android");

        webView.setWebViewClient(new WebViewClientCompat() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(@NonNull WebView view, @NonNull WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (HOST.equals(uri.getHost())) return false;
                openExternal(uri);
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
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
        String url = (source == Page.SRC_LOCAL)
                ? "https://" + HOST + "/local/" + file
                : BASE_URL + file;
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
    /* HTML 响应注入 shim                                                   */
    /* ------------------------------------------------------------------ */

    /** 把 files/pages/ 下的用户导入文件映射成 /local/ 下的静态资源。 */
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
                if (!filePath.startsWith(rootPath + File.separator)) return null;
                if (!f.isFile()) return null;
                String name = f.getName().toLowerCase(Locale.ROOT);
                String mime = mimeOf(name);
                boolean textual = mime.startsWith("text/") || mime.contains("javascript")
                        || mime.contains("json") || mime.contains("xml");
                return new WebResourceResponse(mime, textual ? "UTF-8" : null,
                        new FileInputStream(f));
            } catch (Exception e) {
                return null;
            }
        }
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

            try {
                String html = readAll(resp.getData());
                String shim = readAssetText("web/_hub_shim.js");
                String injected = inject(html, shim);
                byte[] bytes = injected.getBytes("UTF-8");
                return new WebResourceResponse(
                        "text/html", "UTF-8",
                        resp.getStatusCode(),
                        resp.getReasonPhrase() == null ? "OK" : resp.getReasonPhrase(),
                        resp.getResponseHeaders(),
                        new ByteArrayInputStream(bytes));
            } catch (Exception e) {
                return resp;
            }
        }
    }

    private static String inject(String html, String shim) {
        String tag = "<script>\n" + shim + "\n</script>";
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
            return readAll(in);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), "UTF-8");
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

    /** 暴露给页面 JS：window.Android.* */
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
            return "1.2";
        }

        /**
         * 异步 HTTP 请求（可在 JS bridge 线程被调用）。结果通过 __hubHttpCb 回调页面。
         *
         * @param id          请求 id，由页面生成，回调时原样带回
         * @param url         完整 http/https 地址
         * @param method      GET / POST / PUT / DELETE / PATCH / HEAD
         * @param headersJson 请求头 JSON 对象字符串
         * @param body        请求体文本（GET/HEAD 忽略）
         */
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
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android) HTMLHub/1.2");

            String contentType = "application/json; charset=utf-8";
            try {
                if (headersJson != null && !headersJson.isEmpty()) {
                    JSONObject h = new JSONObject(headersJson);
                    Iterator<String> it = h.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = h.optString(k, "");
                        if ("content-type".equalsIgnoreCase(k)) contentType = v;
                        try {
                            rb.header(k, v);
                        } catch (IllegalArgumentException ignored) {
                            // 非法头名直接跳过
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
                        postResult(id, false, 0, "{}", "", e.getMessage() == null ? "网络错误" : e.getMessage());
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
                            postResult(id, false, response.code(), "{}", "", String.valueOf(e.getMessage()));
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

    /** 让 OkHttp 与 WebView 共享 Cookie，登录态接口也能直接用。 */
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
