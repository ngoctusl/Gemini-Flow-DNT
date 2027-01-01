# Keep JavascriptInterface bridge methods intact
-keepclassmembers class com.dnt.aiorchestrator.web.AiWebBridge$JsCallback {
    @android.webkit.JavascriptInterface <methods>;
}
