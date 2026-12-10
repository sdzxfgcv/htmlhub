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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 多线程 Range 分片下载器（Java 重写，算法移植自 YunX 的调度模型，未复制其代码）。
 *
 * 调度模型：
 *   1. 分片规划：片数 = min( max(按体积的基础值, 线程数×8), 文件大小/256KB, 512 )
 *      —— 片数远多于线程数，worker 循环领取，避免"尾部只剩一两路"的并发塌缩。
 *   2. 主池 + 弹性区：主池占 70%（等分），弹性区占 30% 由 ElasticAllocator 按字节顺序发块。
 *   3. 弹性块大小：≈ 单 worker 5 秒的下载量，夹在 [256KB, 4MB]；尾部收缩到 剩余/线程数
 *      （最低 64KB），让所有连接一起冲完最后一段。
 *   4. 慢连接抢占：每 5 秒采样每路速度，< 12KB/s 且已跑够 15 秒、剩余 > 128KB 时断开重连
 *      （从已收字节续传），单路最多 3 次，冷却 10 秒；收尾阶段（在飞 ≤ 3 路）门槛放宽到 3 秒。
 *   5. 断点续传：主池一片一个 part 文件，长度即进度；弹性区按序分配，未完成的块重下。
 */
public class RangeDownloader {

    public interface Callback {
        void onMeta(String fileName, long total, int pieceCount);

        void onProgress(long done, long total, long bytesPerSec, int activeThreads);

        void onDone(File file);

        void onError(String message);
    }

    public static class Config {
        public String url;
        public File target;
        public String fileName;
        public int threads = 32;
        /** <=0 自动分片；>0 固定片大小 */
        public long pieceSize = 0;
        public long[][] pieces;
        public Map<String, String> headers = new HashMap<>();

        public Config(String url, File target) {
            this.url = url;
            this.target = target;
        }
    }

    // ---- YunX 同款参数 ----
    private static final long MIN_ELASTIC_BLOCK = 256L * 1024;
    private static final long MAX_ELASTIC_BLOCK = 4L * 1024 * 1024;
    private static final long MIN_TAIL_BLOCK = 64L * 1024;
    private static final long TARGET_SECONDS = 5L;

    private static final long PREEMPT_TICK_MS = 5000L;
    private static final long PREEMPT_MIN_BPS = 12L * 1024;
    private static final long PREEMPT_MIN_AGE_MS = 15000L;
    private static final long PREEMPT_COOLDOWN_MS = 10000L;
    private static final long PREEMPT_MIN_REMAIN = 128L * 1024;
    private static final int PREEMPT_MAX = 3;
    private static final int PREEMPT_PER_TICK = 2;
    private static final int PREEMPT_ENDGAME_INFLIGHT = 3;
    private static final long PREEMPT_ENDGAME_MIN_AGE_MS = 3000L;

    private static final int BUFFER = 64 * 1024;
    private static final int PIECE_RETRY = 3;
    private static final int MAX_REDIRECT = 6;
    private static final int MAX_THREADS = 64;

    private final Config cfg;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean paused = false;
    private volatile boolean cancelled = false;
    private volatile boolean ticking = false;
    private volatile long totalBytes = -1;
    private volatile int targetThreads;
    private volatile Throwable fatal;
    private volatile long lastTickBytes = 0;
    private volatile long lastTickTime = 0;
    private volatile long speed = 0;
    private volatile long preemptTotal = 0;

    private final Object gateLock = new Object();
    private volatile int activeSlots = 0;
    private final Set<HttpURLConnection> active = new CopyOnWriteArraySet<>();
    private final AtomicLong doneBytes = new AtomicLong(0);
    /** 连续 IO 失败计数：达到阈值自动降并发（CDN 对单文件并发有上限） */
    private final AtomicInteger ioStreak = new AtomicInteger(0);
    private final List<Thread> workers = Collections.synchronizedList(new ArrayList<Thread>());

    private final Map<Long, Diag> inflight = new ConcurrentHashMap<>();
    private final List<Task> allTasks = Collections.synchronizedList(new ArrayList<Task>());

    private Task[] mainPool;
    private final AtomicInteger mainCursor = new AtomicInteger(0);
    private Elastic elastic;
    private File dir;
    private String finalUrl;
    private File target;
    private ScheduledExecutorService watchdog;

    public RangeDownloader(Config cfg, Callback cb) {
        this.cfg = cfg;
        this.cb = cb;
        this.target = cfg.target;
        this.dir = cfg.target.getParentFile();
        this.targetThreads = clamp(cfg.threads);
    }

    // ------------------------------------------------------------------ 对外

    public void start() {
        paused = false;
        cancelled = false;
        fatal = null;
        mainCursor.set(0);
        Thread boot = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runInternal();
                } catch (CancelledSignal ignored) {
                } catch (PauseSignal ignored) {
                } catch (Throwable t) {
                    notifyError(t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            }
        }, "range-dl");
        boot.start();
    }

    public void pause() {
        paused = true;
        closeAll();
        wakeAll();
    }

    public void resume() {
        if (paused) {
            paused = false;
            wakeAll();
            if (!anyWorkerAlive()) start();
        }
    }

    public void cancel() {
        cancelled = true;
        paused = false;
        ticking = false;
        closeAll();
        wakeAll();
        stopWatchdog();
        cleanupParts();
    }

    public void setThreads(int n) {
        targetThreads = clamp(n);
        ensureWorkers(targetThreads);
        wakeAll();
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

    /** 累计抢占次数（调试用） */
    public long getPreemptCount() {
        return preemptTotal;
    }

    private static int clamp(int n) {
        if (n < 1) return 1;
        return Math.min(n, MAX_THREADS);
    }

    // ------------------------------------------------------------------ 主流程

    private void runInternal() throws Exception {
        Probe p = probe();
        finalUrl = p.url;
        if (cfg.fileName == null && p.fileName != null && !p.fileName.isEmpty()) {
            File renamed = new File(dir, p.fileName);
            if (!renamed.equals(target)) target = renamed;
        }

        if (p.total <= 0) {
            notifyMeta(target.getName(), -1, 0);
            streamSingle(p);
            finish();
            return;
        }

        totalBytes = p.total;
        plan();
        if (allTasks.isEmpty()) throw new IOException("文件大小为 0");

        long already = 0;
        for (Task t : allTasks) already += partDone(t);
        doneBytes.set(already);

        notifyMeta(target.getName(), totalBytes, allTasks.size());

        lastTickBytes = already;
        lastTickTime = SystemClock.elapsedRealtime();
        startTick();
        startWatchdog();

        int need = Math.min(targetThreads, Math.min(MAX_THREADS, allTasks.size()));
        ensureWorkers(need);
        waitWorkers();
        ticking = false;
        stopWatchdog();

        if (cancelled) throw new CancelledSignal();
        if (fatal != null) {
            if (fatal instanceof Exception) throw (Exception) fatal;
            throw new IOException(fatal);
        }
        if (paused) throw new PauseSignal();
        for (Task t : allTasks) {
            if (partDone(t) < t.length()) throw new PauseSignal();
        }
        if (doneBytes.get() != totalBytes) {
            throw new IOException("字节数不匹配：" + doneBytes.get() + " / " + totalBytes);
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

    private void plan() throws IOException {
        if (cfg.pieces != null && cfg.pieces.length > 0) {
            List<Task> list = new ArrayList<>();
            long expect = 0;
            long[][] arr = cfg.pieces.clone();
            java.util.Arrays.sort(arr, new Comparator<long[]>() {
                @Override
                public int compare(long[] a, long[] b) {
                    return Long.compare(a[0], b[0]);
                }
            });
            for (int i = 0; i < arr.length; i++) {
                long s = arr[i][0], e = Math.min(arr[i][1], totalBytes - 1);
                if (s != expect) throw new IOException("自定义分片不连续：期望 " + expect + "，实得 " + s);
                expect = e + 1;
                Task t = new Task(s, e, new File(dir, target.getName() + ".part" + i), false);
                list.add(t);
            }
            if (expect != totalBytes) throw new IOException("自定义分片未覆盖完整文件");
            allTasks.addAll(list);
            mainPool = list.toArray(new Task[0]);
            elastic = null;
            return;
        }

        int count = cfg.pieceSize > 0
                ? (int) Math.max(1, (totalBytes + cfg.pieceSize - 1) / cfg.pieceSize)
                : chunkCountFor(totalBytes, targetThreads);
        long chunkSize = (totalBytes + count - 1) / count;

        int mainCount = Math.max(1, count * 7 / 10);          // 主池 70%
        long elasticStart = Math.min(totalBytes, mainCount * chunkSize);

        List<Task> mains = new ArrayList<>();
        for (int i = 0; i < mainCount; i++) {
            long s = i * chunkSize;
            long e = Math.min(s + chunkSize, totalBytes) - 1;
            if (s > e) break;
            Task t = new Task(s, e, new File(dir, target.getName() + ".part" + i), false);
            mains.add(t);
        }
        mainPool = mains.toArray(new Task[0]);
        allTasks.addAll(mains);

        if (elasticStart < totalBytes) {
            // 弹性区续传：删除未完成的 seg，从 elasticStart 重新按序分配
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (f.getName().startsWith(target.getName() + ".seg_")) f.delete();
                }
            }
            elastic = new Elastic(elasticStart, totalBytes, Math.max(1, targetThreads), chunkSize, mainCount);
        }
    }

    /**
     * 分片数规划（对齐 YunX）：
     * 片数 = min( max(按体积基础值, 线程数×8), 文件大小/256KB, 512 )
     */
    public static int chunkCountFor(long total, int threads) {
        if (total <= 0) return 1;
        long minChunk = 256L * 1024;
        int bySize;
        if (total < 5L * 1024 * 1024) bySize = 1;
        else if (total < 50L * 1024 * 1024) bySize = 8;
        else if (total < 500L * 1024 * 1024) bySize = 32;
        else bySize = 64;

        int want = Math.max(bySize, threads * 8);
        int byBytes = (int) Math.max(1, total / minChunk);
        return Math.max(1, Math.min(Math.min(want, byBytes), 512));
    }

    /** 弹性区分配器：按字节顺序发块，块大小随实测速度自适应，尾部收缩 */
    private class Elastic {
        private long nextStart;
        private final long total;
        private final int workers;
        private final long chunkSize;
        private final AtomicInteger seq = new AtomicInteger(0);
        volatile long recentSpeedBps = 0;

        Elastic(long start, long total, int workers, long chunkSize, int seqBase) {
            this.nextStart = start;
            this.total = total;
            this.workers = workers;
            this.chunkSize = chunkSize;
            this.seq.set(seqBase);
        }

        synchronized Task take() {
            if (cancelled || paused) return null;
            if (nextStart >= total) return null;
            long remaining = total - nextStart;
            long base = baseBlock();
            long size = Math.min(base, remaining);
            // 尾部收缩：剩余 <= 线程数×块时，压到 剩余/线程数，所有连接一起收尾
            if (remaining <= (long) workers * base) {
                size = Math.max(MIN_TAIL_BLOCK, remaining / workers);
                size = Math.min(size, remaining);
            }
            long s = nextStart;
            long e = s + size - 1;
            nextStart = e + 1;
            Task t = new Task(s, e, new File(dir, target.getName() + ".seg_" + s + ".part"), true);
            allTasks.add(t);
            return t;
        }

        private long baseBlock() {
            long perWorker = recentSpeedBps > 0 ? recentSpeedBps / Math.max(1, workers) : 0;
            if (perWorker <= 0) return clampBlock(chunkSize);
            return clampBlock(perWorker * TARGET_SECONDS);
        }

        private long clampBlock(long v) {
            return Math.max(MIN_ELASTIC_BLOCK, Math.min(v, MAX_ELASTIC_BLOCK));
        }
    }

    // ------------------------------------------------------------------ 任务与统计

    private static class Task {
        final long start;
        final long end;      // inclusive
        final File part;
        final boolean elastic;

        Task(long start, long end, File part, boolean elastic) {
            this.start = start;
            this.end = end;
            this.part = part;
            this.elastic = elastic;
        }

        long length() {
            return end - start + 1;
        }
    }

    private static class Diag {
        final Task task;
        final long startAt = SystemClock.elapsedRealtime();
        final AtomicLong bytes = new AtomicLong(0);
        final AtomicBoolean preempt = new AtomicBoolean(false);
        volatile long lastBytes = 0;
        volatile long lastAt = startAt;
        volatile long lastBps = 0;
        volatile int preemptCount = 0;
        volatile long lastPreemptAt = 0;

        Diag(Task task) {
            this.task = task;
        }
    }

    private long partDone(Task t) {
        if (!t.part.exists()) return 0;
        return Math.min(t.part.length(), t.length());
    }

    // ------------------------------------------------------------------ 并发调度

    private void ensureWorkers(int n) {
        synchronized (workers) {
            List<Thread> alive = new ArrayList<>();
            for (Thread t : workers) if (t.isAlive()) alive.add(t);
            workers.clear();
            workers.addAll(alive);

            int need = Math.max(1, n);
            while (workers.size() < need) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop();
                    }
                }, "range-dl-" + workers.size());
                workers.add(t);
                t.start();
            }
        }
    }

    private void workerLoop() {
        while (true) {
            if (cancelled || paused || fatal != null) return;
            Task t = nextTask();
            if (t == null) return;
            if (!acquireSlot()) return;
            try {
                download(t);
            } catch (CancelledSignal c) {
                return;
            } catch (PauseSignal ps) {
                return;
            } catch (Throwable e) {
                fatal = e;
                return;
            } finally {
                releaseSlot();
            }
        }
    }

    private Task nextTask() {
        int i = mainCursor.getAndIncrement();
        if (mainPool != null && i < mainPool.length) return mainPool[i];
        if (elastic != null) return elastic.take();
        return null;
    }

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

    private boolean anyWorkerAlive() {
        synchronized (workers) {
            for (Thread t : workers) if (t.isAlive()) return true;
        }
        return false;
    }

    private void waitWorkers() {
        while (true) {
            boolean allDone = true;
            synchronized (workers) {
                for (Thread t : workers) {
                    if (t.isAlive()) {
                        allDone = false;
                        try {
                            t.join(300);
                        } catch (InterruptedException ignored) {
                        }
                    }
                }
            }
            if (allDone) return;
        }
    }

    // ------------------------------------------------------------------ 单片下载（含抢占重连）

    private void download(Task t) throws IOException {
        long have = partDone(t);
        if (have > t.length()) {
            RandomAccessFile raf = new RandomAccessFile(t.part, "rw");
            try {
                raf.setLength(0);
            } finally {
                raf.close();
            }
            have = 0;
        }

        int ioFail = 0;
        while (have < t.length()) {
            if (cancelled) throw new CancelledSignal();
            if (paused) throw new PauseSignal();

            Diag d = new Diag(t);
            d.bytes.set(have);
            d.lastBytes = have;
            inflight.put(t.start, d);
            try {
                fetch(t, t.start + have, d);
                ioStreak.set(0);
                return;
            } catch (PreemptSignal ps) {
                preemptTotal++;
                have = partDone(t);
                if (d.preemptCount >= PREEMPT_MAX) {
                    ioFail++;   // 不再给抢占机会，下一轮靠普通重试
                    if (ioFail > PIECE_RETRY) throw new IOException("分片重连次数超限");
                }
                sleepQuiet(150);
            } catch (IOException e) {
                ioFail++;
                have = partDone(t);
                // 连续失败说明并发超过服务端承受能力（连接被断 / 忽略 Range），自动降档
                int streak = ioStreak.incrementAndGet();
                if (streak >= 4) {
                    ioStreak.set(0);
                    int cur = targetThreads;
                    int next = Math.max(4, cur / 2);
                    if (next < cur) {
                        targetThreads = next;
                        wakeAll();
                    }
                }
                if (ioFail > PIECE_RETRY) {
                    throw new IOException("分片 " + t.start + " 失败: " + e.getMessage());
                }
                sleepQuiet(500L * ioFail);
            } finally {
                inflight.remove(t.start);
            }
        }
    }

    private void fetch(Task t, long from, Diag d) throws IOException {
        long to = t.end;
        HttpURLConnection c = connect(finalUrl, from, to);
        try {
            int code = c.getResponseCode();
            if (code != 206) {
                throw new IOException("期望 206，实得 " + code);
            }
            if (!contentRangeMatches(c.getHeaderField("Content-Range"), from)) {
                throw new IOException("Content-Range 与请求不一致");
            }
            long expect = to - from + 1;
            long written = 0;
            InputStream in = c.getInputStream();
            RandomAccessFile raf = null;
            try {
                raf = new RandomAccessFile(t.part, "rw");
                raf.seek(from - t.start);
                byte[] buf = new byte[BUFFER];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled) throw new CancelledSignal();
                    if (paused) throw new PauseSignal();
                    if (d.preempt.get()) throw new PreemptSignal();
                    long allow = Math.min(n, expect - written);
                    if (allow <= 0) break;
                    raf.write(buf, 0, (int) allow);
                    written += allow;
                    doneBytes.addAndGet(allow);
                    d.bytes.addAndGet(allow);
                    if (written >= expect) break;
                }
            } finally {
                if (raf != null) {
                    try {
                        raf.close();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            if (written != expect) {
                throw new IOException("写入 " + written + " / 预期 " + expect);
            }
        } finally {
            disconnect(c);
        }
    }

    // ------------------------------------------------------------------ 看门狗：慢连接抢占

    private void startWatchdog() {
        if (watchdog != null) return;
        watchdog = Executors.newSingleThreadScheduledExecutor();
        watchdog.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                try {
                    sample();
                } catch (Throwable ignored) {
                }
            }
        }, PREEMPT_TICK_MS, PREEMPT_TICK_MS, TimeUnit.MILLISECONDS);
    }

    private void stopWatchdog() {
        if (watchdog != null) {
            watchdog.shutdownNow();
            watchdog = null;
        }
    }

    private void sample() {
        if (cancelled || paused) return;
        long now = SystemClock.elapsedRealtime();
        int inflightCount = inflight.size();
        int preempted = 0;

        for (Diag d : inflight.values()) {
            long dt = now - d.lastAt;
            if (dt <= 0) continue;
            long b = d.bytes.get();
            long bps = (b - d.lastBytes) * 1000 / dt;
            d.lastBps = bps;
            d.lastBytes = b;
            d.lastAt = now;
        }

        // 全局速度注入弹性分配器
        if (elastic != null) elastic.recentSpeedBps = speed > 0 ? speed : 0;

        for (Diag d : inflight.values()) {
            if (preempted >= PREEMPT_PER_TICK) break;
            if (d.preemptCount >= PREEMPT_MAX) continue;
            long age = now - d.startAt;
            long remain = d.task.length() - d.bytes.get();
            if (remain < PREEMPT_MIN_REMAIN) continue;
            if (d.lastPreemptAt > 0 && now - d.lastPreemptAt < PREEMPT_COOLDOWN_MS) continue;

            boolean endgame = inflightCount <= PREEMPT_ENDGAME_INFLIGHT;
            long minAge = endgame ? PREEMPT_ENDGAME_MIN_AGE_MS : PREEMPT_MIN_AGE_MS;
            // 收尾时放宽阈值：只剩几路在磨，低到 4KB/s 也该换连接
            long threshold = endgame ? Math.max(4 * 1024, PREEMPT_MIN_BPS / 3) : PREEMPT_MIN_BPS;

            if (age >= minAge && d.lastBps < threshold) {
                d.preempt.set(true);
                d.preemptCount++;
                d.lastPreemptAt = now;
                preempted++;
            }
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
                try {
                    total = Long.parseLong(cl);
                } catch (NumberFormatException ignored) {
                }
            }
            totalBytes = total;
            RandomAccessFile raf = new RandomAccessFile(target, "rw");
            try {
                raf.setLength(0);
                InputStream in = c.getInputStream();
                byte[] buf = new byte[BUFFER];
                int n;
                long done = 0;
                lastTickBytes = 0;
                lastTickTime = SystemClock.elapsedRealtime();
                startTick();
                while ((n = in.read(buf)) > 0) {
                    if (cancelled) throw new CancelledSignal();
                    if (paused) throw new PauseSignal();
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
            p.fileName = fileNameFrom(c.getHeaderField("Content-Disposition"), c.getURL().getPath());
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
        try {
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            return -1;
        }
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
                try {
                    v = java.net.URLDecoder.decode(v, "UTF-8");
                } catch (Exception ignored) {
                }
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
        return !(s.contains("/") || s.contains("\\") || s.contains(".."));
    }

    // ------------------------------------------------------------------ 合并

    private void merge() throws IOException {
        List<Task> list = new ArrayList<>(allTasks);
        Collections.sort(list, new Comparator<Task>() {
            @Override
            public int compare(Task a, Task b) {
                return Long.compare(a.start, b.start);
            }
        });
        File tmp = new File(dir, target.getName() + ".merging");
        RandomAccessFile out = new RandomAccessFile(tmp, "rw");
        try {
            out.setLength(0);
            byte[] buf = new byte[256 * 1024];
            for (Task t : list) {
                if (!t.part.exists() || t.part.length() < t.length()) {
                    throw new IOException("分片 " + t.start + " 不完整，无法合并");
                }
                FileInputStream in = new FileInputStream(t.part);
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
            if (!(target.delete() && tmp.renameTo(target))) {
                throw new IOException("合并后重命名失败");
            }
        }
        for (Task t : list) t.part.delete();
    }

    private void cleanupParts() {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        String p1 = target.getName() + ".part";
        String p2 = target.getName() + ".seg_";
        for (File f : fs) {
            String n = f.getName();
            if (n.startsWith(p1) || n.startsWith(p2) || n.endsWith(".merging")) f.delete();
        }
    }

    // ------------------------------------------------------------------ 网络

    private HttpURLConnection connect(String base, long from, long to) throws IOException {
        String cur = base;
        for (int hop = 0; hop <= MAX_REDIRECT; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setUseCaches(false);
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
        try {
            c.disconnect();
        } catch (Exception ignored) {
        }
    }

    private void closeAll() {
        List<HttpURLConnection> list = new ArrayList<>(active);
        active.clear();
        for (HttpURLConnection c : list) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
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
                if (dt >= 500) {
                    long d = doneBytes.get();
                    speed = (long) ((d - lastTickBytes) * 1000.0 / dt);
                    lastTickBytes = d;
                    lastTickTime = now;
                }
                final long d = doneBytes.get();
                final long t = totalBytes;
                final int at = activeSlots;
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
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static class CancelledSignal extends RuntimeException {
    }

    private static class PauseSignal extends RuntimeException {
    }

    private static class PreemptSignal extends RuntimeException {
    }
}
