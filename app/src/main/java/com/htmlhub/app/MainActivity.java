package com.htmlhub.app;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    private RecyclerView list;
    private View empty;
    private TextView count;
    private PageAdapter adapter;

    private interface ImportTask {
        int run() throws Exception;
    }

    private final ActivityResultLauncher<String[]> pickFiles =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null || uris.isEmpty()) return;
                final List<Uri> picked = new ArrayList<>(uris);
                doImport(() -> LocalStore.importUris(MainActivity.this, picked));
            });

    private final ActivityResultLauncher<Uri> pickTree =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri == null) return;
                doImport(() -> LocalStore.importTree(MainActivity.this, uri));
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);

        empty = findViewById(R.id.empty);
        count = findViewById(R.id.count);
        count.setText(R.string.loading);

        list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));

        adapter = new PageAdapter(page -> open(page), page -> onLongPress(page));
        list.setAdapter(adapter);

        loadPages();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adapter != null && adapter.getItemCount() > 0) loadPages();
    }

    private void open(Page page) {
        Intent i = new Intent(MainActivity.this, WebActivity.class);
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

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_main, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == R.id.action_import) {
            showImportDialog();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void showImportDialog() {
        String[] items = {getString(R.string.import_files), getString(R.string.import_folder_hint)};
        new AlertDialog.Builder(this)
                .setTitle(R.string.import_title)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        pickFiles.launch(new String[]{"*/*"});
                    } else {
                        pickTree.launch(null);
                    }
                })
                .show();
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
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show();
                loadPages();
            });
        }, "page-import").start();
    }

    /** 扫描可能较慢，放后台线程。 */
    private void loadPages() {
        new Thread(() -> {
            final List<Page> local = LocalStore.list(getApplicationContext());
            final List<Page> assets = PageRepo.load(getApplicationContext());
            final List<Page> all = new ArrayList<>();
            all.addAll(local);
            all.addAll(assets);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                adapter.submit(all);
                empty.setVisibility(all.isEmpty() ? View.VISIBLE : View.GONE);
                count.setText(getString(R.string.page_count, all.size(), local.size()));
            });
        }, "page-scan").start();
    }
}
