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
    private PageAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);

        empty = findViewById(R.id.empty);
        list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));

        adapter = new PageAdapter(page -> {
            Intent i = new Intent(MainActivity.this, WebActivity.class);
            i.putExtra(WebActivity.EXTRA_FILE, page.file);
            i.putExtra(WebActivity.EXTRA_TITLE, page.title);
            startActivity(i);
        });
        list.setAdapter(adapter);

        List<Page> pages = PageRepo.load(this);
        adapter.submit(pages);
        empty.setVisibility(pages.isEmpty() ? View.VISIBLE : View.GONE);
        TextView count = findViewById(R.id.count);
        count.setText(getString(R.string.page_count, pages.size()));
    }
}
