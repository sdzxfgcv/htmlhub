package com.htmlhub.app;

/** 代表 assets/web 下的一个 HTML 页面。 */
public class Page {
    public final String file;
    public final String title;
    public final String icon;
    public final String desc;

    public Page(String file, String title, String icon, String desc) {
        this.file = file;
        this.title = title;
        this.icon = icon;
        this.desc = desc;
    }
}
