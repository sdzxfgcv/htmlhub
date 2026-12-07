package com.htmlhub.app;

/** 代表一个可打开的页面（内置 assets 或本地导入）。 */
public class Page {

    public static final int SRC_ASSETS = 0;
    public static final int SRC_LOCAL = 1;

    public final int source;
    /** 相对路径：assets 下相对 web/，本地相对 files/pages/ */
    public final String file;
    public final String title;
    public final String icon;
    public final String desc;

    public Page(int source, String file, String title, String icon, String desc) {
        this.source = source;
        this.file = file;
        this.title = title;
        this.icon = icon;
        this.desc = desc;
    }
}
