# 页面 JS 调用的桥接方法不能被裁剪 / 改名
-keepclassmembers class com.htmlhub.app.WebActivity$Bridge {
    public *;
}
-keepclassmembers class com.htmlhub.app.DlBridge {
    public *;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# OkHttp 3.x 的可选平台实现
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

-keepattributes Signature, InnerClasses, EnclosingMethod, Exceptions
