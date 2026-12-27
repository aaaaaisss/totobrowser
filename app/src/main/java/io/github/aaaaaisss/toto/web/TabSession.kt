package io.github.aaaaaisss.toto.web

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.aaaaaisss.toto.core.adblock.AdLayers
import io.github.aaaaaisss.toto.core.model.DarkeningPolicy
import io.github.aaaaaisss.toto.core.model.Settings
import io.github.aaaaaisss.toto.core.url.UrlPolicy
import io.github.aaaaaisss.toto.data.DownloadRequest

/**
 * タブ1枚分のWebViewと、その設定・クライアント。
 * 状態の所有者ではない: URL/タイトル/進捗は [Callbacks] でViewModelへ一方向に報告する。
 * WebView設定の多くは旧ねこぶらうざで実績のある構成を再利用している。
 */
class TabSession(
    val tabId: String,
    val webView: WebView,
    private val callbacks: Callbacks,
    settings: Settings,
    layers: AdLayers,
) {
    interface Callbacks {
        fun onUrlChanged(tabId: String, url: String)
        fun onTitleChanged(tabId: String, title: String)
        fun onProgress(tabId: String, progress: Int)
        fun onHistoryChanged(tabId: String, canGoBack: Boolean, canGoForward: Boolean)
        fun onExternalScheme(tabId: String, url: String)
        fun onDownload(tabId: String, request: DownloadRequest)
        fun onLinkLongPressed(tabId: String, url: String)
    }

    /** document-start が使えない環境向けのフォールバック注入スクリプト。 */
    private var fallbackScript: String? = null
    private var darkMode: Boolean = settings.darkMode

    init {
        configureWebView(settings)
        installClients()
        installScripts(layers)
        applyDarkening(webView.url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(settings: Settings) {
        webView.apply {
            // 旧実装の知見: focus highlight の残像、恒久GPUレイヤーとの競合、
            // edge effect の白い露出を避ける。
            defaultFocusHighlightEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            setLayerType(View.LAYER_TYPE_NONE, null)
            // PiP・バックグラウンド中もrenderer優先度を落とさない（第2弾PiPへの布石）。
            runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // WebView識別子だけを取り除き、通常のモバイルChrome相当のページを要求する。
            userAgentString = userAgentString.replace("; wv", "")
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // 動画プレーヤー初期化やログイン確認を妨げない。
            mediaPlaybackRequiresUserGesture = false
            safeBrowsingEnabled = true
            setNeedInitialFocus(false)
        }
        // ログイン状態と埋め込みプレーヤーの認証をアプリ内で維持する。
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!url.startsWith("https://")) {
                callbacks.onExternalScheme(tabId, url)
                return@DownloadListener
            }
            callbacks.onDownload(
                tabId,
                DownloadRequest(
                    url = url,
                    fileName = URLUtil.guessFileName(url, contentDisposition, mimeType),
                    mimeType = mimeType ?: "",
                    userAgent = userAgent ?: "",
                    cookie = CookieManager.getInstance().getCookie(url),
                    referer = webView.url,
                ),
            )
        })
        // 長押しリンクは第2弾でメニュー化する。入口だけ用意する。
        webView.setOnLongClickListener {
            val result = webView.hitTestResult
            val url = when (result.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                WebView.HitTestResult.IMAGE_TYPE -> result.extra
                else -> null
            }
            if (!url.isNullOrBlank()) callbacks.onLinkLongPressed(tabId, url)
            false
        }
        @Suppress("UNUSED_EXPRESSION")
        settings // 設定のうち生成時に必要なものは darkMode として保持済み
    }

    private fun installClients() {
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                val scheme = request.url.scheme?.lowercase()
                return when (scheme) {
                    "http", "https", "about", "data", "blob" -> false
                    else -> {
                        callbacks.onExternalScheme(tabId, url)
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                callbacks.onUrlChanged(tabId, url)
                applyDarkening(url)
                // document-start 非対応環境ではここで注入する（YouTube系のみ）。
                val script = fallbackScript
                if (script != null && DarkeningPolicy.isVideoPage(url)) {
                    view.evaluateJavascript(script, null)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                callbacks.onUrlChanged(tabId, url)
                callbacks.onProgress(tabId, 100)
                notifyHistory()
                CookieManager.getInstance().flush()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                callbacks.onUrlChanged(tabId, url)
                notifyHistory()
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                callbacks.onProgress(tabId, newProgress)
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank()) callbacks.onTitleChanged(tabId, title)
            }
        }
    }

    private fun installScripts(layers: AdLayers) {
        val script = ScriptRegistry.compose(webView.context, layers) ?: return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView, script, ScriptRegistry.YOUTUBE_ORIGINS,
                )
            }.onFailure { fallbackScript = script }
        } else {
            fallbackScript = script
        }
    }

    /** 暗色化は動画ページを除外して Algorithmic Darkening のみ使う。 */
    fun applyDarkening(url: String?) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(
                webView.settings,
                DarkeningPolicy.allowAlgorithmicDarkening(darkMode, url),
            )
        }
    }

    fun onSettingsChanged(settings: Settings) {
        darkMode = settings.darkMode
        applyDarkening(webView.url)
        // 広告層は document-start 登録のため新規タブから反映される（旧実装と同じ制約）。
    }

    private fun notifyHistory() {
        callbacks.onHistoryChanged(tabId, webView.canGoBack(), webView.canGoForward())
    }

    fun destroy() {
        webView.stopLoading()
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        webView.destroy()
    }

    companion object {
        /** アドレスバー入力や外部インテントのURLをそのまま読める形にする。 */
        fun normalizeForLoad(url: String): String =
            UrlPolicy.upgradeToHttps(url) ?: url
    }
}
