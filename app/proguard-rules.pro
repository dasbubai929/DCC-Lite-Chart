# Keep WebView JavascriptInterface bridge methods when minification is enabled in the future.
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
