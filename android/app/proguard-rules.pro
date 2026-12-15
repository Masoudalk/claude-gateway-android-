# No reflection or third-party runtime code. Keep the JS bridge surface referenced by name.
-keepclassmembers class com.claudegateway.app.MainActivity$Bridge {
    public *;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.claudegateway.core.** { *; }
