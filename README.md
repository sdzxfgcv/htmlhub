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

## 联网 / 绕过 CORS

页面里的 `fetch` 和 `XMLHttpRequest` 会被自动劫持到原生 OkHttp 通道（`assets/web/_hub_shim.js`
在返回 HTML 时自动内联注入 `<head>` 最前面），因此：

- 跨域请求**不受 CORS 限制**，目标服务器不需要返回 `Access-Control-Allow-Origin`
- 与 WebView 共享 Cookie（登录态接口可直接调）
- 支持 `https` 与 `http`（已开启混合内容），默认超时 15s/45s，响应上限 8 MB
- 页面代码无需任何改动，照常 `await fetch(url)`

限制：请求体只支持字符串（`FormData` / `Blob` 会报错，请换成字符串或
`URLSearchParams`）；页面文件需为 UTF-8 编码。

也可以显式调用原生接口：

```js
// 等价于 fetch，但一定走原生
const r = await fetch('https://api.example.com/x', { headers: { 'X-Token': 'abc' } });
```

## 添加页面

### 方式一：运行时导入（APK 不用动，推荐）

1. 打开 App → 右上角「导入」
2. 选「html 文件」（可多选）或「文件夹」（连同 css/js/图片一起导入）
3. 导入的页面立刻出现在首页列表，标题取页面 `<title>`
4. 长按本地页面可删除

文件被复制到 App 私有目录 `files/pages/`，以 `https://appassets.androidplatform.net/local/...`
加载，因此相对路径、同源 `fetch`、网络桥全都正常。**APK 文件本身一个字节都不变，不需要重签名。**

### 方式二：塞进 APK（需要重签名）

APK 是签名过的 zip，往 `assets/web/` 里加文件属于改包，改完必须重新签名（v1 + v2），
签名变了不能覆盖安装，需要先卸载。步骤见下：

1. 用 MT 管理器 / NP 管理器打开 `HTMLHub-x.x-debug.apk`
2. 进入 `assets/web/`，把 `.html` 和配套资源拖进去（可建子目录）
3. 保存后重新签名，再安装
4. 新页面会自动出现（无需改 `pages.json`）

### 方式三：在仓库里加，自动构建

1. 把 `.html` 及其配套 `css/js/图片` 放到 `app/src/main/assets/web/`（可以建子目录）
2. 提交到 `main`，GitHub Actions 自动重新打包

想自定义标题/图标/排序时，把页面登记到 `app/src/main/assets/web/pages.json`（未登记的页面仍然会被自动扫描补在列表后面）：

```json
{
  "pages": [
    { "file": "index.html", "title": "首页", "icon": "🏠", "desc": "集合说明与入口" },
    { "file": "sub/mypage.html", "title": "我的页面", "icon": "✨", "desc": "备注" }
  ]
}
```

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
