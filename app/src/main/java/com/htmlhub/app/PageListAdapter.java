package com.htmlhub.app;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** 用原生 ListView + BaseAdapter，替代 RecyclerView。 */
public class PageListAdapter extends BaseAdapter {

    private final List<Page> data = new ArrayList<>();

    public void submit(List<Page> pages) {
        data.clear();
        data.addAll(pages);
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return data.size();
    }

    @Override
    public Page getItem(int position) {
        return data.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View v = convertView;
        if (v == null) {
            v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_page, parent, false);
        }
        Page p = data.get(position);
        TextView icon = v.findViewById(R.id.icon);
        TextView title = v.findViewById(R.id.title);
        TextView sub = v.findViewById(R.id.sub);
        icon.setText(p.icon);
        title.setText(p.title);
        sub.setText(TextUtils.isEmpty(p.desc) ? p.file : p.desc + "  ·  " + p.file);
        return v;
    }
}
