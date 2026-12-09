package com.htmlhub.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQ_FILES = 1001;
    private static final int REQ_TREE = 1002;

    private ListView list;
    private View empty;
    private TextView count;
    private PageListAdapter adapter;
    private final Handler main = new Handler(Looper.getMainLooper());

    private interface ImportTask {
        int run() throws Exception;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        empty = findViewById(R.id.empty);
        count = findViewById(R.id.count);
        list = findViewById(R.id.list);

        adapter = new PageListAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> open(adapter.getItem(position)));
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            onLongPress(adapter.getItem(position));
            return true;
        });
        findViewById(R.id.btn_import).setOnClickListener(v -> showImportDialog());

        loadPages();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adapter != null && adapter.getCount() > 0) loadPages();
    }

    private void open(Page page) {
        Intent i = new Intent(this, WebActivity.class);
        i.putExtra(WebActivity.EXTRA_SOURCE, page.source);
        i.putExtra(WebActivity.EXTRA_FILE, page.file);
        i.putExtra(WebActivity.EXTRA_TITLE, page.title);
        startActivity(i);
    }

    private void onLongPress(Page page) {
        if (page.source != Page.SRC_LOCAL) return;
        new AlertDialog.Builder(this)
                .setTitle(page.title)
                .setMessage(R.string.delete_confirm)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    LocalStore.delete(this, page.file);
                    loadPages();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showImportDialog() {
        String[] items = {getString(R.string.import_files), getString(R.string.import_folder_hint)};
        new AlertDialog.Builder(this)
                .setTitle(R.string.import_title)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("*/*");
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivityForResult(i, REQ_FILES);
                    } else {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        startActivityForResult(i, REQ_TREE);
                    }
                })
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQ_FILES) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (uris.isEmpty()) return;
            doImport(() -> LocalStore.importUris(this, uris));
        } else if (requestCode == REQ_TREE) {
            Uri uri = data.getData();
            if (uri == null) return;
            doImport(() -> LocalStore.importTree(this, uri));
        }
    }

    private void doImport(final ImportTask task) {
        Toast.makeText(this, R.string.importing, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            try {
                int n = task.run();
                msg = getString(R.string.import_done, n);
            } catch (Exception e) {
                msg = getString(R.string.import_failed, String.valueOf(e.getMessage()));
            }
            final String text = msg;
            main.post(() -> {
                Toast.makeText(this, text, Toast.LENGTH_LONG).show();
                loadPages();
            });
        }, "page-import").start();
    }

    private void loadPages() {
        new Thread(() -> {
            final List<Page> local = LocalStore.list(getApplicationContext());
            final List<Page> assets = PageRepo.load(getApplicationContext());
            final List<Page> all = new ArrayList<>();
            all.addAll(local);
            all.addAll(assets);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                adapter.submit(all);
                empty.setVisibility(all.isEmpty() ? View.VISIBLE : View.GONE);
                count.setText(getString(R.string.page_count, all.size(), local.size()));
            });
        }, "page-scan").start();
    }
}
