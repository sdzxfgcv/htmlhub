package com.htmlhub.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;

import java.util.List;

public class MainActivity extends AppCompatActivity {

    private RecyclerView list;
    private View empty;
    private TextView count;
    private PageAdapter adapter;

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

        adapter = new PageAdapter(page -> {
            Intent i = new Intent(MainActivity.this, WebActivity.class);
            i.putExtra(WebActivity.EXTRA_FILE, page.file);
            i.putExtra(WebActivity.EXTRA_TITLE, page.title);
            startActivity(i);
        });
        list.setAdapter(adapter);

        loadPages();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adapter != null && adapter.getItemCount() > 0) loadPages();
    }

    /** 扫描 assets 可能比较慢，放后台线程，避免首页卡顿。 */
    private void loadPages() {
        new Thread(() -> {
            final List<Page> pages = PageRepo.load(getApplicationContext());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                adapter.submit(pages);
                empty.setVisibility(pages.isEmpty() ? View.VISIBLE : View.GONE);
                count.setText(getString(R.string.page_count, pages.size()));
            });
        }, "page-scan").start();
    }
}
