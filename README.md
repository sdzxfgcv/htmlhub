# HTML 集合（HTMLHub）

把**多个本地 HTML 页面**打包进一个 APK 的安卓壳工程：系统原生 WebView 渲染，不使用 Crosswalk，页面全部离线可用。

## 特性

- 原生 Java + 系统 WebView（体积小，无需 Crosswalk）
- 首页自动列出 `assets/web/` 下的所有页面，点击进入
- 页面通过 `https://appassets.androidplatform.net/assets/web/...` 虚拟域名加载：
  `fetch` / ES Module / `localStorage` / 相对路径引用全部正常，不受 `file://` 的 CORS 限制
- 返回键先回退页面历史，再退出；外链自动交给系统浏览器
- 支持 JS ↔ 原生桥接（Toast / 打开页面 / 关闭页面）
- 深浅色主题自适应

## 添加页面

1. 把 `.html` 及其配套 `css/js/图片` 放到 `app/src/main/assets/web/`（可以建子目录）
2. 在 `app/src/main/assets/web/pages.json` 登记标题与图标：

```json
{
  "pages": [
    { "file": "index.html", "title": "首页", "icon": "🏠", "desc": "集合说明与入口" },
    { "file": "sub/mypage.html", "title": "我的页面", "icon": "✨", "desc": "备注" }
  ]
}
```

3. 提交到 `main`，GitHub Actions 自动重新打包

> `pages.json` 缺失时会自动扫描 `web/` 下所有 `.html`，标题取页面 `<title>`。

## 下载 APK

仓库 **Actions → Build APK → 最新一次运行 → Artifacts → `HTMLHub-apk`**，解压即得
`HTMLHub-1.0-debug.apk`（debug 签名，可直接安装）。

## 页面里可用的原生能力

```js
Android.toast('提示文字');      // 原生 Toast
Android.openPage('about.html'); // 在 App 内跳到另一个本地页面
Android.close();                // 关闭当前页面
Android.appVersion();           // 返回 App 版本号字符串
```

## 目录结构

```
app/src/main/
├── AndroidManifest.xml
├── java/com/htmlhub/app/
│   ├── MainActivity.java    首页列表
│   ├── WebActivity.java     WebView 容器 + 桥接
│   ├── PageRepo.java        读取 pages.json / 扫描 html
│   ├── PageAdapter.java     列表适配器
│   └── Page.java            页面数据模型
├── assets/web/              ← 你的 HTML 页面全放这里
└── res/                     布局、主题、图标
```

## 本地构建（可选）

```bash
gradle assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

CI 使用 JDK 17 + Gradle 8.7 + AGP 8.3.2，minSdk 26 / targetSdk 34。
