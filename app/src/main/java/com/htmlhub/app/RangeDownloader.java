package com.htmlhub.app;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HttpURLConnection 多线程分片下载器。
 *
 * 运行期可调速：setThreads(n) 不重建线程池，靠"槽位（semaphore-on-lock）"控制
 * 同时活跃的分片数 —— 正在跑的分片不中断，跑完才按新并发取下一片。
 */
public class RangeDownloader {

    public interface Callback {
        void onMeta(String fileName, long total, int pieceCount);

        void onProgress(long done, long total, long bytesPerSec, int activeThreads);

        void onDone(File file);

        void onError(String message);
    }

    /** 下载配置：由 JSON 解析得到，或直接 new 出来用 */
    public static class Config {
        public String url;
        public File target;
        /** 显式指定文件名；null 则从 Content-Disposition / URL 推断 */
        public String fileName;
        public int threads = 16;
        public long pieceSize = 8L * 1024 * 1024;
        /** 自定义分片，[start, end] 闭区间；非空时优先于 pieceSize */
        public long[][] pieces;
        public Map<String, String> headers = new HashMap<>();
        /** 单流写入时是否允许暂停后续传（false：暂停即放弃已下部分） */
        public boolean resumeSingleStream = false;

        public Config(String url, File target) {
            this.url = url;
            this.target = target;
        }
    }

    private static final long PART_SIZE_LIMIT = 64L * 1024 * 1024;
    private static final int BUFFER = 64 * 1024;
    private static final int PIECE_RETRY = 3;
    private static final int MAX_REDIRECT = 6;
    private static final int MAX_THREADS = 32;
    private static final long SPEED_WINDOW_MS = 500;

    private final Config cfg;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean paused = false;
    private volatile boolean cancelled = false;
    private volatile boolean ticking = false;
    private volatile long totalBytes = -1;
    private volatile int targetThreads;
    private volatile int activeSlots = 0;
    private volatile Throwable fatal;

    private final Object gateLock = new Object();
    private final Set<HttpURLConnection> active = new CopyOnWriteArraySet<>();
    private final AtomicLong doneBytes = new AtomicLong(0);
    private final AtomicInteger cursor = new AtomicInteger(0);
    private final List<Thread> workers = Collections.synchronizedList(new ArrayList<Thread>());

    private long[] pieceStarts;
    private long[] pieceLens;
    private int pieceCount = 0;
    private volatile long lastTickBytes = 0;
    private volatile long lastTickTime = 0;
    private volatile long speed = 0;
    private String finalUrl;
    private File target;

    public RangeDownloader(Config cfg, Callback cb) {
        this.cfg = cfg;
        this.cb = cb;
        this.target = cfg.target;
        this.targetThreads = clampThreads(cfg.threads);
    }

    // ------------------------------------------------------------------ 对外接口

    public void start() {
        paused = false;
        cancelled = false;
        fatal = null;
        cursor.set(0);
        Thread boot = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runInternal();
                } catch (CancelledSignal ignored) {
                    // 已取消
                } catch (PauseSignal ignored) {
                    // 已暂停，.part 保留
                } catch (Throwable t) {
                    notifyError(t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            }
        }, "range-dl");
        boot.start();
    }

    public void pause() {
        paused = true;
        closeAllConnections();
        wakeAll();
    }

    public void resume() {
        if (paused) {
            paused = false;
            wakeAll();
            // worker 线程在暂停时已退出，重新拉起（靠 .part 长度续传）
            if (!isWorking()) start();
        }
    }

    public void cancel() {
        cancelled = true;
        paused = false;
        ticking = false;
        closeAllConnections();
        wakeAll();
        cleanupParts();
    }

    /** 运行中动态调速：正在跑的分片不中断，后续取片按新并发 */
    public void setThreads(int n) {
        int v = clampThreads(n);
        targetThreads = v;
        ensureWorkers(v);
        wakeAll();
        if (v > 0) {
            // 立刻刷新一次界面上的"活跃线程"预期值
            postTickNow();
        }
    }

    public int getThreads() {
        return targetThreads;
    }

    public long getTotalBytes() {
        return totalBytes;
    }

    public long getDoneBytes() {
        return doneBytes.get();
    }

    public boolean isPaused() {
        return paused;
    }

    private boolean isWorking() {
        synchronized (workers) {
            for (Thread t : workers) if (t.isAlive()) return true;
        }
        return false;
    }

    private static int clampThreads(int n) {
        if (n < 1) return 1;
        return Math.min(n, MAX_THREADS);
    }

    // ------------------------------------------------------------------ 主流程

    private void runInternal() throws Exception {
        Probe p = probe();
        finalUrl = p.url;

        // 文件名：JSON 未指定时用服务端给的名字
        if (cfg.fileName == null && p.fileName != null && !p.fileName.isEmpty()) {
            File renamed = new File(target.getParentFile(), p.fileName);
            if (!renamed.equals(target)) target = renamed;
        }

        if (p.total <= 0) {
            notifyMeta(target.getName(), -1, 0);
            streamSingle(p);
            finish();
            return;
        }

        totalBytes = p.total;
        planPieces();
        if (pieceCount <= 0) throw new IOException("文件大小为 0，无可下载内容");

        int capped = Math.min(targetThreads, Math.min(MAX_THREADS, pieceCount));
        if (capped != targetThreads) {
            targetThreads = capped;      // 片数少于线程数时，线程开再多也是空转
        }

        long already = 0;
        for (int i = 0; i < pieceCount; i++) {
            File f = partFile(i);
            if (f.exists()) already += Math.min(f.length(), pieceLens[i]);
        }
        doneBytes.set(already);
        notifyMeta(target.getName(), totalBytes, pieceCount);

        lastTickBytes = already;
        lastTickTime = SystemClock.elapsedRealtime();
        startTick();

        ensureWorkers(targetThreads);
        waitWorkers();
        ticking = false;

        if (cancelled) throw new CancelledSignal();
        if (fatal != null) {
            if (fatal instanceof Exception) throw (Exception) fatal;
            throw new IOException(fatal);
        }
        if (paused) throw new PauseSignal();

        // 全部结束但仍有缺口（例如暂停后没继续）→ 视为暂停
        for (int i = 0; i < pieceCount; i++) {
            if (pieceLens[i] > 0 && !isComplete(i)) throw new PauseSignal();
        }
        if (doneBytes.get() != totalBytes) {
            throw new IOException("字节数不匹配：已下 " + doneBytes.get() + " / " + totalBytes);
        }

        merge();
        finish();
    }

    private void finish() {
        ticking = false;
        post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onDone(target);
            }
        });
    }

    // ------------------------------------------------------------------ 分片规划

    private void planPieces() throws IOException {
        if (cfg.pieces != null && cfg.pieces.length > 0) {
            int n = cfg.pieces.length;
            long[][] sorted = new long[n][];
            for (int i = 0; i < n; i++) {
                long s = cfg.pieces[i][0];
                long e = cfg.pieces[i][1];
                if (s < 0 || e < s) throw new IOException("分片 " + i + " 非法: " + s + "-" + e);
                sorted[i] = new long[]{s, Math.min(e, totalBytes - 1)};
            }
            java.util.Arrays.sort(sorted, new java.util.Comparator<long[]>() {
                @Override
                public int compare(long[] a, long[] b) {
                    return Long.compare(a[0], b[0]);
                }
            });
            long prevEnd = -1;
            pieceStarts = new long[n];
            pieceLens = new long[n];
            long expectStart = 0;
            for (int i = 0; i < n; i++) {
                if (sorted[i][0] <= prevEnd) throw new IOException("自定义分片存在重叠区间");
                // 必须首尾相接且覆盖 [0, total)，否则会静默产出一个"少字节"的坏文件
                if (sorted[i][0] != expectStart) {
                    throw new IOException("自定义分片不连续：期望起点 " + expectStart
                            + "，实得 " + sorted[i][0]);
                }
                prevEnd = sorted[i][1];
                expectStart = prevEnd + 1;
                pieceStarts[i] = sorted[i][0];
                pieceLens[i] = sorted[i][1] - sorted[i][0] + 1;
            }
            if (expectStart != totalBytes) {
                throw new IOException("自定义分片未覆盖完整文件：覆盖到 " + expectStart
                        + "，总大小 " + totalBytes);
            }
            pieceCount = n;
        } else {
            long size = cfg.pieceSize;
            if (size < 64 * 1024) size = 64 * 1024;
            if (size > PART_SIZE_LIMIT) size = PART_SIZE_LIMIT;
            pieceCount = (int) ((totalBytes + size - 1) / size);
            pieceStarts = new long[pieceCount];
            pieceLens = new long[pieceCount];
            for (int i = 0; i < pieceCount; i++) {
                long s = i * size;
                long e = Math.min(s + size, totalBytes) - 1;
                pieceStarts[i] = s;
                pieceLens[i] = e - s + 1;
            }
        }
    }

    private File partFile(int i) {
        return new File(target.getParentFile(), target.getName() + ".part" + i);
    }

    private boolean isComplete(int i) {
        File f = partFile(i);
        return f.exists() && f.length() >= pieceLens[i];
    }

    // ------------------------------------------------------------------ 并发调度

    private void ensureWorkers(int n) {
        synchronized (workers) {
            // 清理已退出的线程（暂停/取消后 worker 会自行结束）
            List<Thread> alive = new ArrayList<>();
            for (Thread t : workers) if (t.isAlive()) alive.add(t);
            workers.clear();
            workers.addAll(alive);

            int need = Math.min(n, Math.max(1, pieceCount > 0 ? pieceCount : n));
            int i = workers.size();
            while (workers.size() < need) {
                final int seq = i++;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop();
                    }
                }, "range-dl-" + seq);
                workers.add(t);
                t.start();
            }
        }
    }

    /** 等到所有 worker 退出；期间允许 setThreads 追加新线程 */
    private void waitWorkers() {
        while (true) {
            boolean allDone = true;
            for (Thread t : snapshotWorkers()) {
                if (t.isAlive()) {
                    allDone = false;
                    try { t.join(300); } catch (InterruptedException ignored) { }
                }
            }
            if (allDone) return;
        }
    }

    private void workerLoop() {
        while (true) {
            if (cancelled || paused || fatal != null) return;
            if (!acquireSlot()) return;
            try {
                int idx = cursor.getAndIncrement();
                if (idx >= pieceCount) return;
                if (pieceLens[idx] <= 0) continue;
                try {
                    downloadPiece(idx);
                } catch (CancelledSignal c) {
                    throw c;
                } catch (PauseSignal ps) {
                    return;
                } catch (Throwable t) {
                    fatal = t;
                    return;
                }
            } finally {
                releaseSlot();
            }
        }
    }

    /** 拿一个并发槽；槽满则等待（可被 setThreads / pause / cancel 唤醒） */
    private boolean acquireSlot() {
        synchronized (gateLock) {
            while (activeSlots >= targetThreads) {
                if (paused || cancelled || fatal != null) return false;
                try {
                    gateLock.wait(300);
                } catch (InterruptedException e) {
                    return false;
                }
            }
            if (paused || cancelled || fatal != null) return false;
            activeSlots++;
            return true;
        }
    }

    private void releaseSlot() {
        synchronized (gateLock) {
            if (activeSlots > 0) activeSlots--;
            gateLock.notifyAll();
        }
    }

    private void wakeAll() {
        synchronized (gateLock) {
            gateLock.notifyAll();
        }
    }

    private List<Thread> snapshotWorkers() {
        synchronized (workers) {
            return new ArrayList<>(workers);
        }
    }

    // ------------------------------------------------------------------ 单片下载

    private void downloadPiece(int i) throws IOException {
        long start = pieceStarts[i];
        long len = pieceLens[i];
        File part = partFile(i);
        long have = part.exists() ? part.length() : 0;
        if (have > len) {
            RandomAccessFile raf = new RandomAccessFile(part, "rw");
            try { raf.setLength(0); } finally { raf.close(); }
            have = 0;
        }
        if (have >= len) return;

        IOException last = null;
        for (int attempt = 0; attempt <= PIECE_RETRY; attempt++) {
            if (cancelled) throw new CancelledSignal();
            if (paused) throw new PauseSignal();
            try {
                fetchPiece(i, start + have, start + len - 1, part, have);
                return;
            } catch (CancelledSignal c) {
                throw c;
            } catch (PauseSignal ps) {
                throw ps;
            } catch (IOException e) {
                last = e;
                if (attempt < PIECE_RETRY) {
                    sleepQuiet(500L * (attempt + 1));
                    have = part.exists() ? part.length() : 0;
                    if (have >= len) return;
                }
            }
        }
        throw new IOException("分片 " + i + " 失败: " + (last == null ? "unknown" : last.getMessage()));
    }

    private void fetchPiece(int i, long from, long to, File part, long haveStart) throws IOException {
        HttpURLConnection c = connect(finalUrl, from, to);
        try {
            int code = c.getResponseCode();
            if (code != 206) {
                throw new IOException("分片 " + i + " 期望 206，实得 " + code);
            }
            if (!contentRangeMatches(c.getHeaderField("Content-Range"), from)) {
                throw new IOException("分片 " + i + " Content-Range 与请求不一致");
            }
            long expect = to - from + 1;
            long written = 0;
            InputStream in = c.getInputStream();
            RandomAccessFile raf = new RandomAccessFile(part, "rw");
            try {
                raf.seek(haveStart);
                byte[] buf = new byte[BUFFER];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled) throw new CancelledSignal();
                    if (paused) throw new PauseSignal();
                    long allow = Math.min(n, expect - written);
                    if (allow <= 0) break;
                    raf.write(buf, 0, (int) allow);
                    written += allow;
                    doneBytes.addAndGet(allow);
                    if (written >= expect) break;
                }
            } finally {
                try { raf.close(); } catch (Exception ignored) { }
                try { in.close(); } catch (Exception ignored) { }
            }
            if (written != expect) {
                throw new IOException("分片 " + i + " 写入 " + written + " / 预期 " + expect);
            }
        } finally {
            disconnect(c);
        }
    }

    // ------------------------------------------------------------------ 单流回退

    private void streamSingle(Probe p) throws IOException {
        HttpURLConnection c = connect(p.url, -1, -1);
        try {
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code);
            long total = -1;
            String cl = c.getHeaderField("Content-Length");
            if (cl != null) {
                try { total = Long.parseLong(cl); } catch (NumberFormatException ignored) { }
            }
            totalBytes = total;
            File f = target;
            long offset = 0;
            if (cfg.resumeSingleStream && f.exists() && f.length() > 0) {
                offset = f.length();
            }
            RandomAccessFile raf = new RandomAccessFile(f, "rw");
            try {
                if (offset == 0) raf.setLength(0);
                raf.seek(offset);
                InputStream in = c.getInputStream();
                byte[] buf = new byte[BUFFER];
                int n;
                long done = offset;
                doneBytes.set(done);
                lastTickBytes = done;
                lastTickTime = SystemClock.elapsedRealtime();
                startTick();
                while ((n = in.read(buf)) > 0) {
                    if (cancelled) throw new CancelledSignal();
                    if (paused) {
                        if (!cfg.resumeSingleStream) { f.delete(); }
                        throw new PauseSignal();
                    }
                    raf.write(buf, 0, n);
                    done += n;
                    doneBytes.set(done);
                }
                in.close();
            } finally {
                raf.close();
            }
        } finally {
            disconnect(c);
        }
    }

    // ------------------------------------------------------------------ 探测

    private class Probe {
        String url;
        long total;
        String fileName;
    }

    private Probe probe() throws IOException {
        HttpURLConnection c = connect(cfg.url, 0, 0);
        try {
            int code = c.getResponseCode();
            Probe p = new Probe();
            p.url = c.getURL().toString();
            p.fileName = fileNameFrom(c.getHeaderField("Content-Disposition"),
                    c.getURL().getPath());
            if (code == 206) {
                p.total = parseTotal(c.getHeaderField("Content-Range"));
            } else if (code == 200) {
                p.total = -1;
            } else {
                throw new IOException("探测失败 HTTP " + code);
            }
            return p;
        } finally {
            c.disconnect();
        }
    }

    private static long parseTotal(String contentRange) {
        if (contentRange == null) return -1;
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) return -1;
        String t = contentRange.substring(slash + 1).trim();
        if ("*".equals(t)) return -1;
        try { return Long.parseLong(t); } catch (NumberFormatException e) { return -1; }
    }

    private static boolean contentRangeMatches(String contentRange, long wantStart) {
        if (contentRange == null) return false;
        String v = contentRange.trim();
        if (!v.toLowerCase().startsWith("bytes")) return false;
        int sp = v.indexOf(' ');
        if (sp < 0) return false;
        int dash = v.indexOf('-', sp);
        if (dash < 0) return false;
        try {
            return Long.parseLong(v.substring(sp + 1, dash).trim()) == wantStart;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 从 Content-Disposition 或 URL 路径推文件名 */
    public static String fileNameFrom(String disposition, String urlPath) {
        if (disposition != null) {
            int i = disposition.toLowerCase().indexOf("filename*=");
            if (i >= 0) {
                String v = disposition.substring(i + 10).trim();
                int semi = v.indexOf(';');
                if (semi > 0) v = v.substring(0, semi);
                v = v.replace("\"", "").trim();
                int q = v.indexOf("''");
                if (q >= 0) v = v.substring(q + 2);
                try { v = java.net.URLDecoder.decode(v, "UTF-8"); } catch (Exception ignored) { }
                if (isSafeName(v)) return v;
            }
            i = disposition.toLowerCase().indexOf("filename=");
            if (i >= 0) {
                String v = disposition.substring(i + 9).trim();
                int semi = v.indexOf(';');
                if (semi > 0) v = v.substring(0, semi);
                v = v.replace("\"", "").trim();
                if (isSafeName(v)) return v;
            }
        }
        if (urlPath != null) {
            int slash = urlPath.lastIndexOf('/');
            String name = slash >= 0 ? urlPath.substring(slash + 1) : urlPath;
            if (isSafeName(name) && name.contains(".")) return name;
        }
        return null;
    }

    private static boolean isSafeName(String s) {
        if (s == null || s.isEmpty() || s.length() > 200) return false;
        if (s.contains("/") || s.contains("\\") || s.contains("..")) return false;
        return true;
    }

    // ------------------------------------------------------------------ 合并

    private void merge() throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".merging");
        RandomAccessFile out = new RandomAccessFile(tmp, "rw");
        try {
            out.setLength(0);
            byte[] buf = new byte[256 * 1024];
            for (int i = 0; i < pieceCount; i++) {
                File part = partFile(i);
                if (!part.exists() || part.length() < pieceLens[i]) {
                    throw new IOException("分片 " + i + " 缺失或不完整，无法合并");
                }
                FileInputStream in = new FileInputStream(part);
                try {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally {
                    in.close();
                }
            }
        } finally {
            out.close();
        }
        if (!tmp.renameTo(target)) {
            if (!(target.exists() && target.delete() && tmp.renameTo(target))) {
                throw new IOException("合并后重命名失败");
            }
        }
        for (int i = 0; i < pieceCount; i++) partFile(i).delete();
    }

    private void cleanupParts() {
        File parent = target.getParentFile();
        if (parent == null || !parent.isDirectory()) return;
        File[] fs = parent.listFiles();
        if (fs == null) return;
        String prefix = target.getName() + ".part";
        for (File f : fs) if (f.getName().startsWith(prefix)) f.delete();
    }

    // ------------------------------------------------------------------ 网络

    /**
     * 手动跟随重定向：Java 自动跟随会丢 Range / Cookie 等自定义头，
     * 网盘直链基本都是 302 → CDN，必须每一跳都重新带头。
     */
    private HttpURLConnection connect(String base, long from, long to) throws IOException {
        String cur = base;
        for (int hop = 0; hop <= MAX_REDIRECT; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setUseCaches(false);
            // 必须禁压缩，否则字节区间与 Content-Length 对不上
            c.setRequestProperty("Accept-Encoding", "identity");
            if (from >= 0) {
                c.setRequestProperty("Range", "bytes=" + from + "-" + (to >= from ? to : ""));
            }
            for (Map.Entry<String, String> e : cfg.headers.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
            active.add(c);

            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                active.remove(c);
                c.disconnect();
                if (loc == null) throw new IOException("重定向缺少 Location");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            return c;
        }
        throw new IOException("重定向次数超限");
    }

    private void disconnect(HttpURLConnection c) {
        active.remove(c);
        try { c.disconnect(); } catch (Exception ignored) { }
    }

    private void closeAllConnections() {
        List<HttpURLConnection> list = new ArrayList<>(active);
        active.clear();
        for (HttpURLConnection c : list) {
            try { c.disconnect(); } catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------------ 进度

    private void startTick() {
        if (ticking) return;
        ticking = true;
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!ticking || cancelled) return;
                long now = SystemClock.elapsedRealtime();
                long dt = now - lastTickTime;
                if (dt >= SPEED_WINDOW_MS) {
                    long d = doneBytes.get();
                    speed = (long) ((d - lastTickBytes) * 1000.0 / dt);
                    lastTickBytes = d;
                    lastTickTime = now;
                }
                final long d = doneBytes.get();
                final long t = totalBytes;
                final int at;
                synchronized (gateLock) { at = activeSlots; }
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (cb != null) cb.onProgress(d, t, speed, at);
                    }
                });
                main.postDelayed(this, 300);
            }
        };
        main.post(tick);
    }

    private void postTickNow() {
        final long d = doneBytes.get();
        final long t = totalBytes;
        final int at;
        synchronized (gateLock) { at = activeSlots; }
        post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onProgress(d, t, speed, at);
            }
        });
    }

    private void notifyMeta(final String name, final long total, final int pieces) {
        post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onMeta(name, total, pieces);
            }
        });
    }

    private void notifyError(final String msg) {
        ticking = false;
        post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onError(msg);
            }
        });
    }

    private void post(Runnable r) {
        main.post(r);
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private static class CancelledSignal extends RuntimeException { }

    private static class PauseSignal extends RuntimeException { }
}
