package com.htmlhub.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 页面 JS <-> RangeDownloader 的桥。
 *
 *   var id = AndroidDl.start(JSON.stringify({
 *       url: "https://...",           // 必填
 *       name: "a.mp4",                // 可选
 *       threads: 16,                  // 1~32
 *       pieceSize: 8388608,           // 每片字节数
 *       pieces: [[0,8388607], ...],   // 可选，页面自定义分片（必须连续）
 *       headers: { "Cookie": "...", "Referer": "..." }
 *   }));
 *   AndroidDl.setThreads(id, 24);  AndroidDl.pause(id);
 *   AndroidDl.resume(id);          AndroidDl.cancel(id);
 *   AndroidDl.status(id);
 *
 * 回调：
 *   window.dl.onMeta(id, name, total, pieceCount)
 *   window.dl.onProgress(id, done, total, bps, active)
 *   window.dl.onDone(id, privatePath)
 *   window.dl.onExported(id, publicPath)   // 已复制到 系统下载/HTMLHub/
 *   window.dl.onError(id, msg)
 */
public class DlBridge {

    private final Context ctx;
    private final WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, RangeDownloader> tasks = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger(1);

    public DlBridge(Context ctx, WebView web) {
        this.ctx = ctx.getApplicationContext();
        this.web = web;
    }

    // ------------------------------------------------------------------ JS 入口

    @JavascriptInterface
    public int start(String json) {
        try {
            JSONObject o = new JSONObject(json == null ? "{}" : json);
            String url = o.optString("url", "").trim();
            if (url.isEmpty()) throw new IllegalArgumentException("url 不能为空");

            String name = sanitize(o.optString("name", ""));
            if (name.isEmpty()) name = RangeDownloader.fileNameFrom(null, url);
            if (name == null || name.isEmpty()) {
                name = "download_" + System.currentTimeMillis() + ".bin";
            }

            File dir = resolveDir(o.optString("dir", null));
            RangeDownloader.Config c = new RangeDownloader.Config(url, new File(dir, name));
            c.threads = o.optInt("threads", 16);
            long ps = o.optLong("pieceSize", 8L * 1024 * 1024);
            if (ps > 0) c.pieceSize = ps;
            if (o.has("fileName")) c.fileName = sanitize(o.optString("fileName", ""));

            JSONObject hs = o.optJSONObject("headers");
            if (hs != null) {
                Iterator<String> it = hs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    c.headers.put(k, hs.optString(k, ""));
                }
            }

            JSONArray pa = o.optJSONArray("pieces");
            if (pa != null && pa.length() > 0) {
                int n = pa.length();
                long[][] pieces = new long[n][2];
                for (int i = 0; i < n; i++) {
                    JSONArray one = pa.optJSONArray(i);
                    if (one == null || one.length() < 2) {
                        throw new IllegalArgumentException("pieces[" + i + "] 需要 [start, end]");
                    }
                    pieces[i][0] = one.optLong(0);
                    pieces[i][1] = one.optLong(1);
                }
                c.pieces = pieces;
            }

            final int id = seq.getAndIncrement();
            RangeDownloader dl = new RangeDownloader(c, new RangeDownloader.Callback() {
                @Override
                public void onMeta(String n, long total, int pieceCount) {
                    emit("window.dl&&dl.onMeta(" + id + "," + q(n) + "," + total + ","
                            + pieceCount + ")");
                }

                @Override
                public void onProgress(long done, long total, long bps, int active) {
                    emit("window.dl&&dl.onProgress(" + id + "," + done + "," + total + ","
                            + bps + "," + active + ")");
                }

                @Override
                public void onDone(File file) {
                    emit("window.dl&&dl.onDone(" + id + "," + q(file.getAbsolutePath()) + ")");
                    exportToDownloads(id, file);
                }

                @Override
                public void onError(String message) {
                    tasks.remove(id);
                    emit("window.dl&&dl.onError(" + id + "," + q(message) + ")");
                }
            });
            tasks.put(id, dl);
            dl.start();
            return id;
        } catch (Exception e) {
            emit("window.dl&&dl.onError(0," + q(String.valueOf(e.getMessage())) + ")");
            return -1;
        }
    }

    @JavascriptInterface
    public void pause(int id) {
        RangeDownloader d = tasks.get(id);
        if (d != null) d.pause();
    }

    @JavascriptInterface
    public void resume(int id) {
        RangeDownloader d = tasks.get(id);
        if (d != null) d.resume();
    }

    @JavascriptInterface
    public void cancel(int id) {
        RangeDownloader d = tasks.remove(id);
        if (d != null) d.cancel();
    }

    @JavascriptInterface
    public void setThreads(int id, int n) {
        RangeDownloader d = tasks.get(id);
        if (d != null) d.setThreads(n);
    }

    @JavascriptInterface
    public String status(int id) {
        RangeDownloader d = tasks.get(id);
        if (d == null) return "{\"alive\":false}";
        return "{\"alive\":true,\"done\":" + d.getDoneBytes()
                + ",\"total\":" + d.getTotalBytes()
                + ",\"threads\":" + d.getThreads()
                + ",\"paused\":" + d.isPaused() + '}';
    }

    @JavascriptInterface
    public void cancelAll() {
        for (Integer id : tasks.keySet()) {
            RangeDownloader d = tasks.remove(id);
            if (d != null) d.cancel();
        }
    }

    // ------------------------------------------------------------------ 导出到系统"下载"

    private void exportToDownloads(final int id, final File src) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            emit("window.dl&&dl.onExported(" + id + "," + q(src.getAbsolutePath()) + ")");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                Uri uri = null;
                try {
                    String name = src.getName();
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name));
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/HTMLHub");
                    cv.put(MediaStore.MediaColumns.IS_PENDING, 1);

                    uri = ctx.getContentResolver()
                            .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new Exception("无法创建下载记录");

                    InputStream in = new FileInputStream(src);
                    OutputStream out = ctx.getContentResolver().openOutputStream(uri);
                    if (out == null) throw new Exception("无法打开输出流");
                    try {
                        byte[] buf = new byte[256 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    } finally {
                        try { in.close(); } catch (Exception ignored) { }
                        try { out.close(); } catch (Exception ignored) { }
                    }

                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    ctx.getContentResolver().update(uri, done, null, null);

                    tasks.remove(id);
                    src.delete();

                    emit("window.dl&&dl.onExported(" + id + ","
                            + q("Download/HTMLHub/" + name) + ")");
                } catch (Exception e) {
                    // 导出失败：保留私有文件，页面仍能拿到原路径
                    if (uri != null) {
                        try { ctx.getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }
                    }
                    emit("window.dl&&dl.onExported(" + id + ","
                            + q(src.getAbsolutePath()) + ")");
                }
            }
        }, "dl-export").start();
    }

    private static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            String m = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase());
            if (m != null) return m;
        }
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------ 内部

    private File resolveDir(String wanted) {
        File base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (base == null) base = ctx.getFilesDir();
        if (base != null && !base.exists()) base.mkdirs();

        if (wanted == null || wanted.trim().isEmpty()) return base;

        File f = new File(wanted.trim());
        try {
            String basePath = base.getCanonicalPath();
            String wantPath = f.getCanonicalPath();
            if (wantPath.equals(basePath) || wantPath.startsWith(basePath + File.separator)) {
                if (!f.exists()) f.mkdirs();
                return f;
            }
        } catch (Exception ignored) {
        }
        return base;
    }

    private static String sanitize(String name) {
        if (name == null) return "";
        String s = name.trim().replace('\\', '_').replace('/', '_');
        s = s.replace("..", "_");
        if (s.length() > 180) s = s.substring(0, 180);
        return s;
    }

    private static String q(String s) {
        if (s == null) return "\"\"";
        return JSONObject.quote(s);
    }

    private void emit(final String js) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (web != null) web.evaluateJavascript(js, null);
                } catch (Exception ignored) {
                }
            }
        });
    }
}
