# BrowserWebViewRegistry / AdBlockInjector are referenced directly from Kotlin,
# so no class keeps are needed. (MinimalAdBlockClient no longer exists.)

# Methods exposed through WebView JavaScript interfaces must remain callable.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Compose/runtime annotations used by generated code.
-keepattributes *Annotation*
