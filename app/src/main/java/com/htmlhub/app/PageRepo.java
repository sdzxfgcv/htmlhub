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
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 页面清单来源：
 * 1) assets/web/pages.json（推荐，可控制顺序、标题、图标）
 * 2) 自动扫描 assets/web 下所有 .html，标题取 <title>，index.html 排第一
 */
public final class PageRepo {

    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private PageRepo() {
    }

    public static List<Page> load(Context ctx) {
        AssetManager am = ctx.getAssets();
        List<Page> pages = new ArrayList<>();

        // 1) pages.json
        try {
            String json = readAll(am.open("web/pages.json"));
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.optJSONArray("pages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String file = o.optString("file", "").trim();
                    if (file.isEmpty()) continue;
                    if (!file.toLowerCase().endsWith(".html")) file = file + ".html";
                    pages.add(new Page(
                            file,
                            o.optString("title", file),
                            o.optString("icon", "📄"),
                            o.optString("desc", "")));
                }
            }
        } catch (Exception ignored) {
        }

        if (!pages.isEmpty()) return pages;

        // 2) 自动扫描
        try {
            String[] files = am.list("web");
            if (files != null) {
                Arrays.sort(files);
                List<Page> tmp = new ArrayList<>();
                for (String f : files) {
                    if (!f.toLowerCase().endsWith(".html")) continue;
                    tmp.add(new Page(f, guessTitle(am, "web/" + f), "📄", ""));
                }
                // index.html 优先
                for (Page p : tmp) {
                    if (p.file.equalsIgnoreCase("index.html")) pages.add(0, p);
                    else pages.add(p);
                }
            }
        } catch (IOException ignored) {
        }

        return pages;
    }

    private static String guessTitle(AssetManager am, String path) {
        try (InputStream in = am.open(path)) {
            byte[] buf = new byte[8192];
            int n = in.read(buf);
            if (n <= 0) return path;
            String head = new String(buf, 0, n, "UTF-8");
            Matcher m = TITLE.matcher(head);
            if (m.find()) {
                String t = m.group(1).replaceAll("\\s+", " ").trim();
                if (!t.isEmpty()) return t;
            }
        } catch (IOException ignored) {
        }
        return path;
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
