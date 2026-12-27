package io.github.aaaaaisss.toto.web

import android.content.Context
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import io.github.aaaaaisss.toto.core.adblock.effectiveLayers
import io.github.aaaaaisss.toto.core.adblock.AdLayers
import io.github.aaaaaisss.toto.core.model.Settings
import io.github.aaaaaisss.toto.core.model.Tab

/**
 * タブID -> WebView の保持者。Activity寿命で1つだけ作る。
 * 表示は単一の FrameLayout へ選択タブのWebViewだけを差し替える方式で、
 * 非選択タブは onPause して裏で回し続けない。
 * 状態（URL・タイトル等）は持たず、ViewModelが所有する。
 */
class WebViewPool(
    private val context: Context,
    private val callbacks: TabSession.Callbacks,
) {
    private val sessions = mutableMapOf<String, TabSession>()
    private var settings: Settings = Settings()
    private var shownTabId: String? = null

    fun applySettings(newSettings: Settings) {
        settings = newSettings
        sessions.values.forEach { it.onSettingsChanged(newSettings) }
    }

    /** セッションを取得する。無ければ作り、タブのURLを初期ロードする。 */
    fun obtain(tab: Tab): TabSession {
        sessions[tab.id]?.let { return it }
        val webView = WebView(context)
        val layers = effectiveLayers(settings.adBlockingEnabled, AdLayers())
        val session = TabSession(tab.id, webView, callbacks, settings, layers)
        sessions[tab.id] = session
        if (!tab.isHome) {
            webView.loadUrl(TabSession.normalizeForLoad(tab.url))
        }
        return session
    }

    /** 選択タブを表示し、他を止める。 */
    fun showIn(container: FrameLayout, tab: Tab) {
        val session = obtain(tab)
        if (shownTabId != tab.id) {
            sessions.forEach { (id, s) ->
                if (id == tab.id) s.webView.onResume() else s.webView.onPause()
            }
            shownTabId = tab.id
        }
        if (session.webView.parent !== container) {
            container.removeAllViews()
            (session.webView.parent as? ViewGroup)?.removeView(session.webView)
            container.addView(
                session.webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    fun load(tabId: String, url: String) {
        sessions[tabId]?.webView?.loadUrl(TabSession.normalizeForLoad(url))
    }

    fun goBack(tabId: String) {
        sessions[tabId]?.webView?.let { if (it.canGoBack()) it.goBack() }
    }

    fun goForward(tabId: String) {
        sessions[tabId]?.webView?.let { if (it.canGoForward()) it.goForward() }
    }

    fun reload(tabId: String) {
        sessions[tabId]?.webView?.reload()
    }

    fun stopLoading(tabId: String) {
        sessions[tabId]?.webView?.stopLoading()
    }

    fun close(tabId: String) {
        val session = sessions.remove(tabId) ?: return
        (session.webView.parent as? ViewGroup)?.removeView(session.webView)
        session.destroy()
        if (shownTabId == tabId) shownTabId = null
    }

    fun destroyAll() {
        sessions.keys.toList().forEach(::close)
    }
}
