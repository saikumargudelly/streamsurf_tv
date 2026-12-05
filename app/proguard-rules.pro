# Veyra Proguard rules
# Keep webview interfaces and native callbacks
-keepattributes *Annotation*,JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class dev.veyra.tv.browser.engine.VeyraWebViewController$VeyraJsBridge {
    *;
}
