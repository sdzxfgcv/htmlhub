package com.htmlhub.app;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 页面清单：
 * 1) pages.json 里登记的页面（决定顺序、标题、图标）
 * 2) 自动递归扫描 assets/web 下所有 .html，未登记的补在后面（标题取 <title>）
 *
 * 这样无论是重新打包，还是用 MT 管理器直接往 APK 的 assets/web 里塞文件，都能被识别。
 */
public final class PageRepo {

    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final String WEB_DIR = "web";
    private static final int MAX_DEPTH = 4;

    private PageRepo() {
    }

    public static List<Page> load(Context ctx) {
        AssetManager am = ctx.getAssets();
        LinkedHashMap<String, Page> map = new LinkedHashMap<>();

        readManifest(am, map);
        scan(am, "", 0, map);

        List<Page> pages = new ArrayList<>(map.values());
        moveIndexFirst(pages);
        return pages;
    }

    private static void readManifest(AssetManager am, LinkedHashMap<String, Page> map) {
        try {
            String json = readAll(am.open(WEB_DIR + "/pages.json"));
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.optJSONArray("pages");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String file = o.optString("file", "").trim();
                if (file.isEmpty()) continue;
                if (file.startsWith("/")) file = file.substring(1);
                if (!file.toLowerCase(Locale.ROOT).endsWith(".html")) file = file + ".html";
                if (map.containsKey(file)) continue;
                map.put(file, new Page(
                        Page.SRC_ASSETS, file,
                        o.optString("title", file),
                        o.optString("icon", "📄"),
                        o.optString("desc", "")));
            }
        } catch (Exception ignored) {
            // 没有 pages.json 或格式不对，走自动扫描
        }
    }

    /** 递归扫描 assets/web，遇到 .html 就登记，遇到目录就继续往下。 */
    private static void scan(AssetManager am, String relDir, int depth,
                             LinkedHashMap<String, Page> map) {
        if (depth > MAX_DEPTH) return;
        String path = relDir.isEmpty() ? WEB_DIR : WEB_DIR + "/" + relDir;
        String[] names;
        try {
            names = am.list(path);
        } catch (IOException e) {
            return;
        }
        if (names == null || names.length == 0) return;

        Arrays.sort(names);
        for (String name : names) {
            String childRel = relDir.isEmpty() ? name : relDir + "/" + name;
            if (name.toLowerCase(Locale.ROOT).endsWith(".html")) {
                if (!map.containsKey(childRel)) {
                    map.put(childRel, new Page(Page.SRC_ASSETS, childRel,
                            guessTitle(am, WEB_DIR + "/" + childRel, childRel), "📄", ""));
                }
            } else {
                scan(am, childRel, depth + 1, map);
            }
        }
    }

    private static void moveIndexFirst(List<Page> pages) {
        for (int i = 0; i < pages.size(); i++) {
            if (pages.get(i).file.equalsIgnoreCase("index.html")) {
                if (i > 0) {
                    Page p = pages.remove(i);
                    pages.add(0, p);
                }
                return;
            }
        }
    }

    private static String guessTitle(AssetManager am, String path, String fallback) {
        try (InputStream in = am.open(path)) {
            byte[] buf = new byte[16384];
            int n = in.read(buf);
            if (n <= 0) return fallback;
            String head = new String(buf, 0, n, "UTF-8");
            Matcher m = TITLE.matcher(head);
            if (m.find()) {
                String t = m.group(1).replaceAll("\\s+", " ").trim();
                if (!t.isEmpty()) return t;
            }
        } catch (IOException ignored) {
        }
        return fallback;
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        }
    }
}
