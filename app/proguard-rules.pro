# Veyra Proguard rules
# Keep webview interfaces, WebView callbacks, and ProfileInstaller under R8 Full Mode
-keepattributes JavascriptInterface,Annotation,*Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class dev.veyra.tv.browser.engine.VeyraWebViewController$VeyraJsBridge {
    *;
}
-keepclassmembers class * extends android.webkit.WebViewClient {
    <methods>;
}
-keepclassmembers class * extends android.webkit.WebChromeClient {
    <methods>;
}
-keep class androidx.profileinstaller.ProfileInstallReceiver {
    *;
}
