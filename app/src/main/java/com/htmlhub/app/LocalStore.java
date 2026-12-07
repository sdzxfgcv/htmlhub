package com.htmlhub.app;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import androidx.documentfile.provider.DocumentFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用户自己导入的页面，存放在 App 私有目录 files/pages/ 下。
 * 完全不动 APK：通过 SAF 选择文件/文件夹后复制进来，再由 WebView 以
 * https://appassets.androidplatform.net/local/... 加载。
 */
public final class LocalStore {

    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private LocalStore() {
    }

    public static File root(Context c) {
        File d = new File(c.getFilesDir(), "pages");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static List<Page> list(Context c) {
        List<Page> out = new ArrayList<>();
        File root = root(c);
        scan(root, root, out);
        Collections.sort(out, new Comparator<Page>() {
            @Override
            public int compare(Page a, Page b) {
                return a.file.compareToIgnoreCase(b.file);
            }
        });
        return out;
    }

    private static void scan(File root, File dir, List<Page> out) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        for (File f : files) {
            if (f.isDirectory()) {
                scan(root, f, out);
                continue;
            }
            String name = f.getName().toLowerCase(Locale.ROOT);
            if (!name.endsWith(".html") && !name.endsWith(".htm")) continue;
            String rel = relative(root, f);
            out.add(new Page(Page.SRC_LOCAL, rel, titleOf(f), "📥", "本地导入"));
        }
    }

    private static String relative(File root, File f) {
        String r = root.getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.startsWith(r)) {
            p = p.substring(r.length());
            if (p.startsWith(File.separator)) p = p.substring(1);
        }
        return p.replace(File.separatorChar, '/');
    }

    /** 导入用户选中的一批文件（每个文件复制到独立的导入目录）。 */
    public static int importUris(Context c, List<Uri> uris) throws IOException {
        File base = new File(root(c), "f_" + System.currentTimeMillis());
        if (!base.mkdirs() && !base.isDirectory()) throw new IOException("无法创建目录");
        int n = 0;
        for (Uri u : uris) {
            String name = displayName(c, u);
            if (name == null || name.isEmpty()) name = "page_" + n + ".html";
            File dst = new File(base, sanitize(name));
            try (InputStream in = c.getContentResolver().openInputStream(u)) {
                if (in == null) continue;
                copy(in, dst);
                n++;
            } catch (Exception ignored) {
                // 单个文件失败不影响其它
            }
        }
        return n;
    }

    /** 导入整个文件夹（保留内部目录结构，css/js/图片都会一起带过来）。 */
    public static int importTree(Context c, Uri treeUri) throws IOException {
        DocumentFile dir = DocumentFile.fromTreeUri(c, treeUri);
        if (dir == null) return 0;
        String name = dir.getName();
        File base = new File(root(c), "d_" + sanitize(name == null ? "import" : name)
                + "_" + System.currentTimeMillis());
        if (!base.mkdirs() && !base.isDirectory()) throw new IOException("无法创建目录");
        return copyTree(c, dir, base, 0);
    }

    private static int copyTree(Context c, DocumentFile dir, File dst, int depth) {
        if (depth > 8) return 0;
        int n = 0;
        DocumentFile[] children = dir.listFiles();
        for (DocumentFile child : children) {
            String name = child.getName();
            if (name == null) continue;
            File target = new File(dst, sanitize(name));
            if (child.isDirectory()) {
                if (target.mkdirs() || target.isDirectory()) {
                    n += copyTree(c, child, target, depth + 1);
                }
            } else {
                try (InputStream in = c.getContentResolver().openInputStream(child.getUri())) {
                    if (in == null) continue;
                    copy(in, target);
                    n++;
                } catch (Exception ignored) {
                }
            }
        }
        return n;
    }

    public static void delete(Context c, String rel) {
        File root = root(c);
        File f = new File(root, rel);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        File parent = f.getParentFile();
        if (parent != null && !parent.equals(root)) {
            String[] left = parent.list();
            if (left != null && left.length == 0) {
                //noinspection ResultOfMethodCallIgnored
                parent.delete();
            }
        }
    }

    private static void copy(InputStream in, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String displayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, null, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                int idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return cur.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return uri.getLastPathSegment();
    }

    private static String sanitize(String name) {
        String s = name.replace('/', '_').replace('\\', '_').trim();
        if (s.isEmpty() || s.equals(".") || s.equals("..")) s = "file";
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    private static String titleOf(File f) {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while (total < 16384 && (n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                total += n;
            }
            String head = new String(bo.toByteArray(), "UTF-8");
            Matcher m = TITLE.matcher(head);
            if (m.find()) {
                String t = m.group(1).replaceAll("\\s+", " ").trim();
                if (!t.isEmpty()) return t;
            }
        } catch (Exception ignored) {
        }
        return f.getName();
    }
}
