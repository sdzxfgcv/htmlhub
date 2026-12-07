package com.htmlhub.app;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class PageAdapter extends RecyclerView.Adapter<PageAdapter.VH> {

    public interface OnPageClick {
        void onPage(Page page);
    }

    private final List<Page> data = new ArrayList<>();
    private final OnPageClick listener;

    public PageAdapter(OnPageClick listener) {
        this.listener = listener;
    }

    public void submit(List<Page> pages) {
        data.clear();
        data.addAll(pages);
        notifyDataSetChanged();
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView icon;
        final TextView title;
        final TextView sub;

        VH(View v) {
            super(v);
            icon = v.findViewById(R.id.icon);
            title = v.findViewById(R.id.title);
            sub = v.findViewById(R.id.sub);
        }
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_page, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        final Page p = data.get(position);
        h.icon.setText(p.icon);
        h.title.setText(p.title);
        h.sub.setText(TextUtils.isEmpty(p.desc) ? p.file : p.desc + "  ·  " + p.file);
        h.itemView.setOnClickListener(v -> {
            if (listener != null) listener.onPage(p);
        });
    }

    @Override
    public int getItemCount() {
        return data.size();
    }
}
