package io.github.aaaaaisss.toto

import android.app.Application
import androidx.webkit.WebViewCompat

class BrowserApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashDiagnostics.install(this)
        // 端末のSystem WebView/Chrome実装差を診断できるよう、URLや閲覧内容を含めず提供元と版だけを記録する。
        val providerResult = runCatching { WebViewCompat.getCurrentWebViewPackage(this) }
        val provider = providerResult.getOrNull()
        CrashDiagnostics.record(
            "webview_provider",
            if (provider != null) {
                "package=${provider.packageName.orEmpty()}\nversion=${provider.versionName.orEmpty()}"
            } else {
                val failure = providerResult.exceptionOrNull()
                "provider=unavailable" +
                    (failure?.let { "\n${it.javaClass.simpleName}: ${it.message.orEmpty()}" } ?: "")
            }
        )
    }
}
