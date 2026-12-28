package io.github.aaaaaisss.toto.web

import io.github.aaaaaisss.toto.core.bridge.BridgeRateLimiter
import io.github.aaaaaisss.toto.core.url.UrlPolicy

import java.lang.ref.WeakReference

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.URLUtil
import androidx.webkit.SafeBrowsingResponseCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import android.content.Intent
import io.github.aaaaaisss.toto.CrashDiagnostics
import io.github.aaaaaisss.toto.MainActivity
import io.github.aaaaaisss.toto.data.BrowserSettings
import io.github.aaaaaisss.toto.data.BrowserDownloadRequest
import io.github.aaaaaisss.toto.data.BrowserTab
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap


/** Soulは端末のデータセーバー経由で Save-Data: on を送っており、YouTube広告が出ない。同じ条件を再現する。 */
private const val YOUTUBE_SAVE_DATA = true
private val SAVE_DATA_HEADERS = mapOf("Save-Data" to "on")
private fun WebView.loadWithSaveData(url: String, adBlockingEnabled: Boolean) {
    if (YOUTUBE_SAVE_DATA && adBlockingEnabled && UrlPolicy.isYoutubeUrl(url)) loadUrl(url, SAVE_DATA_HEADERS) else loadUrl(url)
}
private val YOUTUBE_SAVE_DATA_SCRIPT = """
(function(){
  if (window.__totoSaveData) return; window.__totoSaveData = true;
  try {
    var c = navigator.connection;
    if (c) Object.defineProperty(c, 'saveData', { get: function(){ return true; }, configurable: true });
  } catch (e) {}
  function sameSite(u){
    try { var h = new URL(u, location.href).hostname; return h === 'youtube.com' || h.endsWith('.youtube.com'); } catch (e) { return false; }
  }
  var of = window.fetch;
  if (of) window.fetch = function(input, init){
    try {
      var url = (typeof input === 'string') ? input : (input && input.url);
      if (sameSite(url)) {
        if (input instanceof Request && !init) {
          var h0 = new Headers(input.headers); h0.set('Save-Data','on');
          input = new Request(input, { headers: h0 });
        } else {
          init = Object.assign({}, init || {});
          var h = new Headers(init.headers || (input instanceof Request ? input.headers : undefined));
          h.set('Save-Data','on'); init.headers = h;
        }
      }
    } catch (e) {}
    return of.call(this, input, init);
  };
  var oo = XMLHttpRequest.prototype.open, os = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(m, u){ this.__totoSD = sameSite(u); return oo.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function(){ try { if (this.__totoSD) this.setRequestHeader('Save-Data','on'); } catch (e) {} return os.apply(this, arguments); };
})();
""".trimIndent()

/** メディアブリッジ通知。レート制限の同一値判定に使うため値として表す。 */
private sealed interface MediaBridgeEvent {
    data class Play(val title: String?, val url: String?) : MediaBridgeEvent
    data object Pause : MediaBridgeEvent
    data object Ended : MediaBridgeEvent
}

/** boundsブリッジ通知（画面座標）。レート制限の同一値判定に使う。 */
private data class VideoBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

class BrowserWebViewRegistry(
    private val context: Context
) {
    /** YouTube用。document-start scriptがブリッジ経由で読む、現在の再生速度。 */
    @Volatile private var youtubePlaybackRate: Float = 1.0f
    @Volatile private var playbackRateInitialized: Boolean = false

    private val entries = ConcurrentHashMap<String, Entry>()

    /** document-start登録が効いているか。未対応時はonPageStartedでフォールバック注入する。 */
    @Volatile private var adDocumentStartSupported: Boolean = true

    /**
     * ネットワーク遮断の分類別件数（測定用）。shouldInterceptRequestは
     * バックグラウンドスレッドから呼ばれるためConcurrentHashMapで数え、
     * 診断ログへの書き出しは初回と50件ごとに絞る（毎回書くとファイルI/Oで遅くなる）。
     */
    private val adNetworkBlockedCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val adNetworkBlockedTotal = java.util.concurrent.atomic.AtomicInteger(0)

    private fun recordAdNetworkBlocked(category: String, via: String) {
        adNetworkBlockedCounts.getOrPut(category) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
        val total = adNetworkBlockedTotal.incrementAndGet()
        if (total == 1 || total % 50 == 0) {
            CrashDiagnostics.record(
                "ad_network_blocked",
                "via=$via\ntotal=$total\n" +
                    adNetworkBlockedCounts.entries.sortedBy { it.key }
                        .joinToString("\n") { "${it.key}=${it.value.get()}" }
            )
        }
    }

    /**
     * JSブリッジのオリジン検証。ブリッジ自体は全ページに露出するため、呼び出し時に
     * 現在のトップ文書がHTTPSであることをネイティブ側で確認する。
     * サブフレームからの呼び出しはトップ文書で近似する（フレーム単位の判定は将来課題）。
     *
     * 判定結果はURL文字列をキーにキャッシュする。ブリッジ連打時に毎回URI解析を
     * 走らせないためで、URLが変われば再判定するので失効処理は要らない。
     * 戻り値は「HTTPS文書のhost」。非HTTPS・host解釈不能ならnull。
     */
    private fun bridgeOriginHost(tabId: String): String? {
        val entry = entries[tabId] ?: return null
        val url = entry.activeDocumentUrl ?: entry.webView.url ?: return null
        entry.bridgeOriginCache?.let { (cachedUrl, host) -> if (cachedUrl == url) return host }
        val host = if (UrlPolicy.isHttpsUrl(url)) UrlPolicy.hostOf(url) else null
        entry.bridgeOriginCache = url to host
        return host
    }

    private fun isBridgeOriginAllowed(tabId: String): Boolean = bridgeOriginHost(tabId) != null

    /** PiP要求はYouTubeか、ユーザーが動画操作を許可したホストだけに限る。 */
    private fun isPipBridgeOriginAllowed(tabId: String): Boolean {
        val host = bridgeOriginHost(tabId) ?: return false
        val entry = entries[tabId] ?: return false
        return UrlPolicy.isYoutubeHost(host, includeShortLink = true) ||
            UrlPolicy.hostMatchesAnyConfigured(host, entry.settings.videoControlHosts)
    }

    /**
     * ブリッジ通知用レートリミッタをWebView（タブ）単位で作る。
     * 遅延配信はWebViewのUIスレッドキューへ載せ、タブ破棄後の配信は捨てる。
     */
    private fun <T> bridgeRateLimiter(
        tabId: String,
        view: WebView,
        minIntervalMs: Long,
        dedupeWindowMs: Long = Long.MAX_VALUE,
        deliver: (T) -> Unit,
    ): BridgeRateLimiter<T> = BridgeRateLimiter(
        minIntervalMs = minIntervalMs,
        dedupeWindowMs = dedupeWindowMs,
        clock = SystemClock::uptimeMillis,
        schedule = { delayMs, task -> view.postDelayed(Runnable { task() }, delayMs) },
        deliver = { value -> if (entries[tabId]?.isActive == true) deliver(value) },
    )

    fun obtain(tab: BrowserTab, settings: BrowserSettings, callbacks: BrowserWebCallbacks): WebView {
        if (!playbackRateInitialized) {
            youtubePlaybackRate =
                if (settings.videoPlaybackRate.isFinite()) settings.videoPlaybackRate.coerceIn(0.25f, 4.0f) else 1.0f
            playbackRateInitialized = true
        }
        val entry = entries[tab.id] ?: Entry(createWebView(tab.id, settings)).also { entries[tab.id] = it }
        entry.callbacks = callbacks
        if (entry.settings.shortsAutoAdvance != settings.shortsAutoAdvance) {
            // document-start登録は生成時固定のため、既存タブへはsetterで即時反映する。
            entry.webView.evaluateJavascript(
                "(function(){try{if(window.__totoSetShortsAutoAdvance)window.__totoSetShortsAutoAdvance(${settings.shortsAutoAdvance});}catch(_e){}})();",
                null
            )
        }
        entry.settings = settings
        entry.adBlockingEnabled = settings.adBlockingEnabled
        ensureYoutubePictureInPictureScript(entry)
        val currentUrl = entry.loadedUrl ?: tab.lastRequestedUrl
        configure(
            entry.webView,
            settings,
            UrlPolicy.isVideoPlaybackUrl(currentUrl),
            false,
            currentUrl
        )
        if (entry.loadedUrl == null) {
            entry.loadedUrl = tab.lastRequestedUrl
            entry.activeDocumentUrl = tab.lastRequestedUrl
            entry.rearmPageLifecycle(tab.lastRequestedUrl)
            CrashDiagnostics.recordWebViewNavigation(tab.lastRequestedUrl)
            entry.webView.loadWithSaveData(tab.lastRequestedUrl, settings.adBlockingEnabled)
        }
        return entry.webView
    }

    fun load(tabId: String, url: String) {
        entries[tabId]?.let { entry ->
            if (UrlPolicy.isHttpsUrl(url)) {
                // 新規遷移はユーザーの意図を優先し、連打で残った旧ページへの戻る要求を破棄する。
                entry.cancelBackNavigation()
                entry.loadedUrl = url
                entry.documentIsAlreadyDark = false
                entry.rearmPageLifecycle(url)
                // shouldInterceptRequest はUIスレッド外から呼ばれ得るため、
                // コールバック内で WebView.url を読む代わりに遷移前に親URLを保持する。
                entry.activeDocumentUrl = url
                // onPageStartedより前に旧文書の白い最終フレームを隠す。暗色化除外サイトから
                // 通常サイトへ連続遷移しても、白いページが先に見える状態を作らない。
                CrashDiagnostics.recordWebViewNavigation(url)
                entry.webView.loadWithSaveData(url, entry.settings.adBlockingEnabled)
            } else entry.callbacks.onBlockedNavigation(url)
        }
    }

    fun reload(tabId: String) = entries[tabId]?.let { entry ->
        entry.cancelBackNavigation()
        val url = entry.webView.url.orEmpty()
        entry.activeDocumentUrl = url
        entry.rearmPageLifecycle(url)
        entry.webView.reload()
    }

    /**
     * 戻る要求をWebViewの遷移完了ごとに一件ずつ処理する。連打時に古いBackForwardListを読んで
     * 操作を落とさず、履歴を使い切った場合はcallbackでホームへ戻す。
     *
     * @return 要求を受理した場合はtrue。開始時点で履歴がない場合だけfalse。
     */
    fun goBack(tabId: String): Boolean {
        val entry = entries[tabId] ?: return false
        if (!entry.beginBackNavigation()) return true
        val view = entry.webView
        if (!canNavigateHistory(view, -1)) {
            entry.cancelBackNavigation()
            return false
        }
        val history = view.copyBackForwardList()
        val targetUrl = history.getItemAtIndex(history.currentIndex - 1).url
        entry.activeDocumentUrl = targetUrl
        entry.rearmPageLifecycle(targetUrl)
        view.goBack()
        return true
    }

    fun canGoBack(tabId: String): Boolean = entries[tabId]?.webView?.let { canNavigateHistory(it, -1) } == true

    fun canGoForward(tabId: String): Boolean = entries[tabId]?.webView?.let { canNavigateHistory(it, 1) } == true

    private fun canNavigateHistory(view: WebView, direction: Int): Boolean {
        val history = view.copyBackForwardList()
        val targetIndex = history.currentIndex + direction
        return targetIndex in 0 until history.size && UrlPolicy.isHttpsUrl(history.getItemAtIndex(targetIndex).url)
    }

    private fun notifyHistoryState(tabId: String, view: WebView) {
        entries[tabId]?.callbacks?.onHistoryState(
            tabId = tabId,
            canGoBack = canNavigateHistory(view, -1),
            canGoForward = canNavigateHistory(view, 1)
        )
    }

    /** WebViewが戻る先を反映した後だけ、連打で積んだ次の戻る要求を実行する。 */
    private fun completeBackNavigation(tabId: String, entry: Entry, view: WebView) {
        if (!entry.completeBackNavigation()) return
        view.post {
            if (!entry.isActive) return@post
            if (!goBack(tabId)) entry.callbacks.onBackHistoryExhausted(tabId)
        }
    }



    /** SPA遷移を含む実際の表示URL。共有とrenderer再作成ではタブ保存値より優先する。 */
    fun currentUrl(tabId: String): String? = entries[tabId]?.let { entry ->
        entry.webView.url?.takeIf(UrlPolicy::isHttpsUrl)
            ?: entry.activeDocumentUrl?.takeIf(UrlPolicy::isHttpsUrl)
            ?: entry.loadedUrl?.takeIf(UrlPolicy::isHttpsUrl)
    }

    /**
     * 選択タブの通常WebViewをActivity rootのnative hostへ接続する。
     *
     * 重要: タブ切替では以前のWebViewを親から絶対に外さない。
     * WebViewをremoveView()するとChromiumが描画先を失ったと判断し、YouTubeの
     * HTML5動画・音声再生を停止する端末があるため、各タブのWebViewを同じhostに
     * 接続したまま積層し、選択タブだけを最前面へ移動する。
     */
    fun attachToNativeHost(tabId: String, host: ViewGroup): Boolean {
        val view = entries[tabId]?.webView ?: return false
        if (view.parent !== host) {
            // 新しくhostへ接続するWebViewだけを移動する。
            // 既にhost内にいる非選択タブのWebViewには触れない。
            (view.parent as? ViewGroup)?.removeView(view)
            host.addView(view, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        // 非選択WebViewもVISIBLEのままhostに保持する。選択WebViewを前面に置けば、
        // 画面上ではそれが全面を覆うため、背面タブの表示がユーザーへ露出することはない。
        view.visibility = View.VISIBLE
        view.bringToFront()
        // 非選択タブはVISIBLE保持のまま（動画停止回避）だが、renderer優先度は下げて
        // メモリ圧迫時に背面タブから回収させる。選択タブだけIMPORTANT。
        entries.forEach { (id, entry) ->
            runCatching {
                entry.webView.setRendererPriorityPolicy(
                    if (id == tabId) WebView.RENDERER_PRIORITY_IMPORTANT else WebView.RENDERER_PRIORITY_WAIVED,
                    false
                )
            }
        }
        return true
    }


    /**
     * Fulgurisと同じく、翻訳はGoogle Translateのページ遷移として実行する。
     * 端末内モデルや本文DOMの置換を使わないため、動的ページの部分翻訳・再スキャン・
     * 大容量JNIを持たず、ブラウザの戻る操作で原文へ戻れる。
     */
    fun translateToJapanese(tabId: String) = entries[tabId]?.let { entry ->
        val sourceUrl = entry.webView.url.orEmpty()
        val translateUrl = googleTranslateUrl(sourceUrl)
        when {
            translateUrl == null -> entry.callbacks.onNotice("HTTPSページの読み込み完了後に翻訳してください。")
            UrlPolicy.isGoogleTranslateUrl(sourceUrl) -> entry.callbacks.onNotice("このページはすでにGoogle翻訳で開かれています。")
            else -> load(tabId, translateUrl)
        }
    }

    /** 現ページを MHTML として一時保存し、UI 側でユーザーが選んだ保存先へ書き出す。 */
    fun savePageArchive(tabId: String, title: String) = entries[tabId]?.let { entry ->
        val archiveDirectory = File(context.cacheDir, "page_archives").apply { mkdirs() }
        val baseName = title.ifBlank { "page" }.replace(Regex("[^A-Za-z0-9._-]+"), "_").take(64).ifBlank { "page" }
        val target = File(archiveDirectory, "${baseName}_${System.currentTimeMillis()}.mht")
        entry.webView.saveWebArchive(target.absolutePath, false) { savedPath ->
            val archive = savedPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
            if (archive != null) entry.callbacks.onPageArchiveReady(archive.absolutePath, archive.name)
            else entry.callbacks.onNotice("ページを保存できませんでした。読み込み完了後にもう一度お試しください。")
        }
    }
    fun goForward(tabId: String) = entries[tabId]?.let { entry ->
        entry.webView.takeIf { canNavigateHistory(it, 1) }?.let { view ->
            val history = view.copyBackForwardList()
            val targetUrl = history.getItemAtIndex(history.currentIndex + 1).url
            entry.activeDocumentUrl = targetUrl
            entry.rearmPageLifecycle(targetUrl)
            view.goForward()
            view.post { notifyHistoryState(tabId, view) }
        }
    }
    /** 動画操作overlayから現在タブ内のvideo要素へ再生速度を適用する。
     * DOM全体を250msごとに走査したりratechangeを人工発火させず、動画生成・再生開始時だけ再適用する。
     */
    fun setVideoPlaybackRate(tabId: String, rate: Float) {
        val safeRate = if (rate.isFinite()) rate.coerceIn(0.25f, 4.0f) else 1.0f
        youtubePlaybackRate = safeRate
        playbackRateInitialized = true
        entries[tabId]?.webView?.evaluateJavascript(
            """
            (function(rate){
              window.__httpsBrowserPlaybackRate = rate;

              function applyRateToVideo(v){
                if(!v || v.tagName !== 'VIDEO') return;
                try {
                  // Observer/timerは最初のrateをクロージャに保持するため、
                  // 再生速度変更後は常に最新のグローバル値を参照する。
                  var currentRate = window.__httpsBrowserPlaybackRate;
                  if (typeof currentRate !== 'number') return;
                  if (Math.abs(v.defaultPlaybackRate - currentRate) > 0.001) {
                    v.defaultPlaybackRate = currentRate;
                  }
                  // YouTubeはプレーヤー内部の速度で上書きし直すため、内部APIにも同じ速度を渡す。
                  var player = v.closest ? v.closest('.html5-video-player') : null;
                  player = player || document.getElementById('movie_player');
                  var adShowing = player && player.classList && player.classList.contains('ad-showing');
                  if (!adShowing && player && typeof player.setPlaybackRate === 'function') {
                    var internal = typeof player.getPlaybackRate === 'function' ? player.getPlaybackRate() : -1;
                    if (Math.abs(internal - currentRate) > 0.001) player.setPlaybackRate(currentRate);
                  }
                  if (Math.abs(v.playbackRate - currentRate) > 0.001) {
                    v.playbackRate = currentRate;
                  }
                } catch (_) {}
              }

              function applyAll(){
                document.querySelectorAll('video').forEach(applyRateToVideo);
              }

              applyAll();

              if (!window.__httpsBrowserPlaybackRateObserver) {
                var observer = new MutationObserver(function(records){
                  records.forEach(function(record){
                    if(record.type !== 'childList') return;
                    record.addedNodes.forEach(function(node){
                      if(!node || node.nodeType !== 1) return;
                      if(node.tagName === 'VIDEO') applyRateToVideo(node);
                      if(node.querySelectorAll) node.querySelectorAll('video').forEach(applyRateToVideo);
                    });
                  });
                });
                observer.observe(document.documentElement || document, {childList:true, subtree:true});

                document.addEventListener('loadedmetadata', function(event){
                  if(event.target && event.target.tagName === 'VIDEO') applyRateToVideo(event.target);
                }, true);
                document.addEventListener('canplay', function(event){
                  if(event.target && event.target.tagName === 'VIDEO') applyRateToVideo(event.target);
                }, true);
                document.addEventListener('play', function(event){
                  if(event.target && event.target.tagName === 'VIDEO') applyRateToVideo(event.target);
                }, true);
                // ページ側が速度を戻した瞬間に、選択中の速度へ戻す。
                document.addEventListener('ratechange', function(event){
                  var v = event.target;
                  if(!v || v.tagName !== 'VIDEO') return;
                  var r = window.__httpsBrowserPlaybackRate;
                  if (typeof r === 'number' && Math.abs(v.playbackRate - r) > 0.001) {
                    setTimeout(function(){ applyRateToVideo(v); }, 0);
                  }
                }, true);

                // YouTubeは同じvideo要素のsrcだけを差し替えることがあるため、
                // DOMイベントだけでは速度指定が外れる。低頻度の再適用で実動画を追従する。
                if (window.__httpsBrowserPlaybackRateTimer) {
                  clearInterval(window.__httpsBrowserPlaybackRateTimer);
                }
                window.__httpsBrowserPlaybackRateTimer = setInterval(applyAll, 400);

                window.__httpsBrowserPlaybackRateObserver = observer;
              }
            })($safeRate);
            """.trimIndent(),
            null
        )
    }

    /**
     * Activity PiPへ入る直前だけ、ページの描画をactive video一枚へ限定する。
     * Android Viewのscale/translationはWebView内の動画合成面へ確実に適用されないため、
     * DOM側でviewportいっぱいに配置する。PiP終了時はstyleを丸ごと削除して元ページへ戻す。
     */
    fun prepareInlinePipContent(tabId: String, onReady: (Boolean) -> Unit) {
        entries[tabId]?.webView?.evaluateJavascript(
            """
            (function(){
              try {
                var videos=Array.from(document.querySelectorAll('video'));
                if(!videos.length) return false;
                var STYLE_ID='__toto_browser_inline_pip_style';
                // PiP遷移完了後にもう一度prepareが走る。その時点でYouTubeが対象を
                // pauseしていたりviewportが縮んでいたりしても、固定済みの対象を
                // 別リールへ差し替えない。隔離中か再生中の既存対象は維持する。
                var existing=window.__totoBrowserInlinePipVideo;
                var alreadyIsolated=!!document.getElementById(STYLE_ID);
                var active=null;
                if(existing && existing.isConnected && (alreadyIsolated || !existing.paused)){
                  active=existing;
                } else {
                  // DOM順の最初の再生中videoではなく、再生中・非ミュート・可視面積で選ぶ。
                  // ショートの非アクティブリール（ミュート再生・画面外）を掴まないため。
                  var bestScore=-1;
                  videos.forEach(function(v){
                    var r=v.getBoundingClientRect();
                    var iw=Math.max(0,Math.min(r.right,window.innerWidth)-Math.max(r.left,0));
                    var ih=Math.max(0,Math.min(r.bottom,window.innerHeight)-Math.max(r.top,0));
                    var score=(r.width>0&&r.height>0)?(iw*ih):0;
                    if(!v.paused && !v.ended && v.readyState>0) score+=1e12;
                    if(!v.muted) score+=1e9;
                    if(v.classList && v.classList.contains('html5-main-video')) score+=1e6;
                    if(score>bestScore){bestScore=score;active=v;}
                  });
                }
                if(!active) return false;

                var old=document.getElementById(STYLE_ID);
                if(old) old.remove();

                document.querySelectorAll('[data-toto-pip-ancestor]').forEach(function(e){
                  e.removeAttribute('data-toto-pip-ancestor');
                });
                document.querySelectorAll('[data-toto-pip-video]').forEach(function(e){
                  e.removeAttribute('data-toto-pip-video');
                });

                var style=document.createElement('style');
                style.id=STYLE_ID;
                style.textContent=
                  'html,body{margin:0!important;padding:0!important;overflow:hidden!important;background:#000!important;}' +
                  '*{visibility:hidden!important;}' +
                  '[data-toto-pip-ancestor]{visibility:visible!important;background:transparent!important;border-color:transparent!important;box-shadow:none!important;overflow:visible!important;transform:none!important;filter:none!important;contain:none!important;will-change:auto!important;perspective:none!important;}' +
                  '[data-toto-pip-video]{visibility:visible!important;position:fixed!important;left:0!important;top:0!important;right:auto!important;bottom:auto!important;width:100vw!important;height:100vh!important;min-width:0!important;min-height:0!important;max-width:none!important;max-height:none!important;margin:0!important;padding:0!important;object-fit:contain!important;background:#000!important;object-position:center!important;z-index:2147483647!important;transform:none!important;}';
                (document.head||document.documentElement).appendChild(style);

                var node=active;
                while(node && node.nodeType===1){
                  node.setAttribute('data-toto-pip-ancestor','1');
                  node=node.parentElement;
                }
                // 隔離CSSは100vw/100vh + object-fit:containで窓に収める。
                // 以前あったCSS変数による寸法指定は未使用で、遷移前の寸法を
                // 固定してしまうため置かない。
                active.setAttribute('data-toto-pip-video','1');
                window.__totoBrowserInlinePipVideo=active;
                // PiP窓の小さい寸法をページへ見せない（プレーヤーが止まる経路を断つ）。
                if(window.__totoSetPipViewportSpoof) window.__totoSetPipViewportSpoof(true);
                // 自動再開側へ対象を固定させる（サイズ・比率判定に依存させない）。
                if(window.__totoPinPipTarget) window.__totoPinPipTarget(active);
                return true;
              } catch(e) {
                // 途中で失敗したら有効化済みの寸法偽装を残さない。
                // ただし隔離が成立済み（PiP遷移後の再prepare等）ならPiP中のはずなので解除しない。
                try {
                  if(!document.getElementById('__toto_browser_inline_pip_style') && window.__totoSetPipViewportSpoof) {
                    window.__totoSetPipViewportSpoof(false);
                  }
                } catch(_e) {}
                return false;
              }
            })();
            """.trimIndent(),
            { result -> onReady(result == "true") }
        ) ?: onReady(false)
    }

    fun restoreInlinePipContent(tabId: String) {
        entries[tabId]?.webView?.evaluateJavascript(
            """
            (function(){
              try{
                if(window.__totoSetPipViewportSpoof) window.__totoSetPipViewportSpoof(false);
                var style=document.getElementById('__toto_browser_inline_pip_style');
                if(style) style.remove();
                document.querySelectorAll('[data-toto-pip-video]').forEach(function(e){
                  e.removeAttribute('data-toto-pip-video');
                });
                document.querySelectorAll('[data-toto-pip-ancestor]').forEach(function(e){
                  e.removeAttribute('data-toto-pip-ancestor');
                });
                if(window.__totoUnpinPipTarget) window.__totoUnpinPipTarget();
                window.__totoBrowserInlinePipVideo=null;
              }catch(_e){}
            })();
            """.trimIndent(),
            null
        )
    }

    /**
     * 通常表示の動画を、ページの全画面（custom view）経由でPiPへ載せるための準備。
     * 通常表示のままPiPにするとページ全体の合成が続いてカクつくため、全画面と同じ経路にする。
     * Fullscreen APIはユーザー操作が必要なので、ページ側で1回だけタップを横取りしてrequestFullscreenを呼び、
     * Android側から本物のタッチイベントを1回送る。横取り中のタップはページへ渡さない（再生/停止が切り替わらない）。
     */
    fun requestVideoFullscreenByTap(tabId: String, onArmed: (Boolean) -> Unit = {}) {
        val view = entries[tabId]?.webView ?: return onArmed(false)
        view.evaluateJavascript(FULLSCREEN_TAP_ARM_SCRIPT) { result ->
            val armed = result?.contains("armed") == true
            onArmed(armed)
            if (!armed) return@evaluateJavascript
            view.post {
                val x = (view.width / 2f).coerceAtLeast(1f)
                val y = (view.height / 2f).coerceAtLeast(1f)
                val downTime = android.os.SystemClock.uptimeMillis()
                val down = android.view.MotionEvent.obtain(downTime, downTime, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
                down.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                view.dispatchTouchEvent(down)
                down.recycle()
                view.postDelayed({
                    val up = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, x, y, 0)
                    up.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    view.dispatchTouchEvent(up)
                    up.recycle()
                }, 40L)
            }
        }
    }

    fun exitVideoFullscreen(tabId: String) {
        entries[tabId]?.webView?.evaluateJavascript(
            "(function(){try{var d=document;if(d.fullscreenElement&&d.exitFullscreen){var p=d.exitFullscreen();if(p&&p.catch)p.catch(function(){});}else if(d.webkitFullscreenElement&&d.webkitExitFullscreen){d.webkitExitFullscreen();}}catch(_e){}})();",
            null
        )
    }

    /**
     * PiPを閉じた（アプリへ戻らず停止した）ときに再生を明示的に止める。
     * visibility偽装・自動再開・対象固定が効いたままだと、ページは「まだ見えている」と
     * 思い込んで音声だけバックグラウンドで流れ続ける。toto-user-intentのpauseで
     * 自動再開とポーリングを止め、固定と寸法偽装も解除してから全videoを止める。
     * PiPからアプリへ復帰するケースでは呼ばない（再生継続が正しい）。
     */
    fun pauseMediaAfterPipClose(tabId: String) {
        val webView = entries[tabId]?.webView ?: return
        webView.evaluateJavascript(
            """
            (function(){
              try { document.dispatchEvent(new CustomEvent('toto-user-intent', {detail: 'pause'})); } catch (_) {}
              try { if (window.__totoUnpinPipTarget) window.__totoUnpinPipTarget(); } catch (_) {}
              try { if (window.__totoSetPipViewportSpoof) window.__totoSetPipViewportSpoof(false); } catch (_) {}
              document.querySelectorAll('video').forEach(function(v){
                try { if (!v.paused) v.pause(); } catch (_) {}
              });
            })();
            """.trimIndent(),
            null
        )
        // 破棄経路（最近のアプリから消す等）ではJS評価が届かないことがあるため、
        // ネイティブ側でもWebViewを止める。復帰時はresumeWebViewRenderingが再開する。
        runCatching { webView.onPause() }
    }

    /** PiP寸法偽装の明示切替。全画面custom view経由のPiPなど、prepareを通らない経路から使う。冪等。 */
    fun setPipViewportSpoof(tabId: String, active: Boolean) {
        entries[tabId]?.webView?.evaluateJavascript(
            "(function(){try{if(window.__totoSetPipViewportSpoof)window.__totoSetPipViewportSpoof($active);}catch(_e){}})();",
            null
        )
    }

    /**
     * ページ遷移時の寸法偽装の強制解除。PiP中・遷移中の遷移（ショート自動送りの
     * SPA遷移等）では解除しない。PiP外の遷移で偽装が残っていると、遷移先が
     * デスクトップ幅を見てデスクトップ版表示やロボット確認を返すため、ここで断つ。
     */
    private fun forceReleasePipViewportSpoofIfNotInPip(view: WebView) {
        if ((context as? MainActivity)?.pipActiveOrTransitioning == true) return
        view.evaluateJavascript(
            "(function(){try{if(window.__totoSetPipViewportSpoof)window.__totoSetPipViewportSpoof(false);}catch(_e){}})();",
            null
        )
    }

    /** PiPから戻った直後に、ページへviewportの再計測を促す（下半分が黒いまま残るのを防ぐ）。 */
    fun dispatchViewportResize(tabId: String) {
        entries[tabId]?.webView?.evaluateJavascript(
            "(function(){try{window.dispatchEvent(new Event('resize'));}catch(_e){}})();",
            null
        )
    }

    fun seekVideo(tabId: String, seconds: Int) {
        val safeSeconds = seconds.coerceIn(-60, 60)
        entries[tabId]?.webView?.evaluateJavascript(
            "(function(){var v=window.__totoBrowserInlinePipVideo;if(!v||!v.isConnected){v=Array.from(document.querySelectorAll('video')).find(function(x){return !x.paused&&!x.ended;})||document.querySelector('video');}if(v){v.currentTime=Math.max(0,Math.min(v.duration||Infinity,v.currentTime+$safeSeconds));}})();",
            null
        )
    }

    /** PiPの中央ボタンから、現在タブの実動画を再生/停止する。 */
    fun toggleVideoPlayback(tabId: String) {
        entries[tabId]?.webView?.evaluateJavascript(
            """
            (function(){
              var media = Array.from(document.querySelectorAll('video'));
              var pinned = window.__totoBrowserInlinePipVideo;
              var active = (pinned && pinned.isConnected) ? pinned
                : (media.find(function(v){ return !v.paused && !v.ended; }) || media[0]);
              if (!active) return;
              var intent = (active.paused || active.ended) ? 'play' : 'pause';
              try { document.dispatchEvent(new CustomEvent('toto-user-intent', {detail: intent})); } catch (_) {}
              if (intent === 'play') {
                active.play().catch(function(){});
              } else {
                active.pause();
              }
            })();
            """.trimIndent(),
            null
        )
    }

    /**
     * バックグラウンド/PiPから戻った直後に、WebViewの描画とタイマーを再開させる。
     * 離脱中にsurfaceが破棄されると、復帰後にページ上半分だけ描かれて
     * 下半分が黒いまま残ることがあるため、再レイアウトと再描画を明示する。
     */
    fun resumeWebViewRendering(tabId: String) {
        entries[tabId]?.webView?.apply {
            runCatching { onResume() }
            runCatching { resumeTimers() }
            forceLayout()
            requestLayout()
            invalidate()
        }
    }

    fun scrollBy(tabId: String, deltaY: Int) = entries[tabId]?.webView?.scrollBy(0, deltaY)
    fun scrollToFraction(tabId: String, fraction: Float) = entries[tabId]?.let { entry ->
        val safeFraction = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        // AndroidのcontentHeightはWebView倍率・端末実装差で物理scrollYと一致しない。
        // ページ自身のCSS文書高さとviewportから最大scrollYを求め、ピッカーの0..1を
        // ページ先頭..末尾の0..1へ比例変換する。
        val fractionLiteral = safeFraction.toString()
        entry.webView.evaluateJavascript(
            "(function(){var d=document.documentElement,b=document.body;var h=Math.max(d?d.scrollHeight:0,b?b.scrollHeight:0);var v=window.innerHeight||document.documentElement.clientHeight;window.scrollTo(0,Math.max(0,(h-v)*$fractionLiteral));})();",
            null
        )
    }

    fun remove(tabId: String) {
        entries.remove(tabId)?.let { entry ->
            entry.isActive = false
            runCatching { entry.youtubePictureInPictureScriptHandler?.remove() }
            entry.youtubePictureInPictureScriptHandler = null
            entry.cookieFlushRunnable?.let(entry.webView::removeCallbacks)
            entry.cookieFlushRunnable = null
            (entry.webView.parent as? ViewGroup)?.removeView(entry.webView)
            entry.webView.apply {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                destroy()
            }
        }
    }

    fun destroyAll() {
        entries.keys.toList().forEach(::remove)
    }

    /** 画面そのものが閉じる時だけ、ネイティブフィルタを解放する。 */
    fun close() {
        destroyAll()
        // 遅延集約中のCookieもアプリ終了時には確実にディスクへ反映する。
        runCatching { CookieManager.getInstance().flush() }
    }

    fun clearAllBrowsingData() {
        entries.values.forEach { entry ->
            entry.webView.clearHistory()
            entry.webView.clearCache(true)
            entry.webView.clearFormData()
        }
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        destroyAll()
    }

    private fun createWebView(tabId: String, settings: BrowserSettings): WebView = object : WebView(context) {
        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            val scrollRange = ((contentHeight * (entries[tabId]?.pageScale ?: 1f)).toInt() - height).coerceAtLeast(0)
            val fraction = if (scrollRange == 0) 0f else t.toFloat() / scrollRange
            entries[tabId]?.callbacks?.onScrollPosition(tabId, fraction.coerceIn(0f, 1f))
        }
    }.apply {
        setBackgroundColor(android.graphics.Color.BLACK)
        // FulgurisのWebViewEx/XML設定と同じく、ページ全体へかかるAndroidのfocus highlightを
        // 無効化する。WebViewの実描画面へ半透明のfocus層が残る端末差を避ける。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) defaultFocusHighlightEnabled = false
        isFocusable = true
        isFocusableInTouchMode = true
        // WebViewへ恒久的なオフスクリーンGPUレイヤーを強制しない。
        // HTML5動画はChromiumが専用の合成面を管理するため、通常のLAYER_TYPE_NONEに委ねる。
        // これによりGoogle動画プレビューの映像面と親WebViewの黒白レイヤーの競合を避ける。
        setLayerType(View.LAYER_TYPE_NONE, null)
        // PiP・バックグラウンド中もrendererの優先度を落とさず、動画のコマ落ちを防ぐ。
        runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
        // 独自の右端レールを使うため、横方向のedge effect/scrollbarが動画の左端に
        // 白いレイヤーとして露出しないよう、WebView標準のスクロール装飾を無効化する。
        overScrollMode = View.OVER_SCROLL_NEVER
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        getSettings().apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // WebView専用UA分岐を避け、通常のモバイルChrome相当のページを要求する。
            // "; wv" と "Version/x.y" はWebViewだけが付ける痕跡で、通常Chromeの
            // UAには無い。残すとUAだけでWebViewと分かり、ロボット確認の材料になる。
            userAgentString = UrlPolicy.chromeLikeUserAgent(userAgentString)
            // Fulgurisの標準モバイル表示に合わせ、viewportの拡大縮小を強制しない。
            // WebViewはコンテンツ領域の直接の子なので、アプリ側のhostサイズ補正は不要。
            useWideViewPort = false
            loadWithOverviewMode = false
            databaseEnabled = true
            setSupportMultipleWindows(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // 動画ページのプレーヤー初期化やログイン確認を妨げない。
            mediaPlaybackRequiresUserGesture = false
            safeBrowsingEnabled = true
            // Fulgurisの通常タブと同じく、初期フォーカスによるページ先頭への不要なscrollを避ける。
            setNeedInitialFocus(false)
        }
        // ログイン状態と埋め込みプレーヤーの認証をアプリ内で維持する。
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        // ページへ公開するのは再生videoの幅・高さを受け取るread-onlyの数値窓口だけ。
        // 任意URLやJavaScript実行機能を公開しない。
        //
        // ブリッジ通知は全て BridgeRateLimiter を通す。JS側にも重複抑制はあるが、
        // ページ側スクリプトの暴走・悪意ある連打でUIスレッドを塞がないための上限。
        // 間隔の根拠:
        // - 寸法 100ms: 変化はメタデータ確定・画質切替時で秒単位。10回/秒で十分。
        // - bounds 50ms: スクロール追従用。20回/秒あればPiP矩形の追従に足りる。
        // - メディア 200ms: 人の再生/停止トグルより短く、イベントバーストより長い。
        //   同一通知の抑制窓は1秒（JS側の2秒間隔の再通知は塞がない）。
        // - PiP 1秒: pointerupとclickの二重発火を1回にまとめ、遷移中の再要求も抑える。
        // いずれも間隔内の最新値は落とさず遅らせて届ける（最終状態を失わない）。
        val targetWebView = this
        val dimensionsLimiter = bridgeRateLimiter<Pair<Int, Int>>(
            tabId, targetWebView, DIMENSIONS_BRIDGE_MIN_INTERVAL_MS
        ) { (width, height) -> entries[tabId]?.callbacks?.onVideoDimensions(tabId, width, height) }
        addJavascriptInterface(object {
            @JavascriptInterface
            fun report(width: Int, height: Int) {
                if (!isBridgeOriginAllowed(tabId)) return
                if (width in 1..16384 && height in 1..16384) {
                    dimensionsLimiter.offer(width to height)
                }
            }
        }, VIDEO_DIMENSIONS_BRIDGE_NAME)
        // inline videoのDOM表示矩形をAndroid側へ通知する。解像度とは別に、現在画面に見えている領域を追跡する。
        val boundsLimiter = bridgeRateLimiter<VideoBounds>(
            tabId, targetWebView, BOUNDS_BRIDGE_MIN_INTERVAL_MS
        ) { bounds ->
            entries[tabId]?.callbacks?.onVideoBounds(tabId, bounds.left, bounds.top, bounds.right, bounds.bottom)
        }
        addJavascriptInterface(object {
            @JavascriptInterface
            fun report(left: Int, top: Int, width: Int, height: Int, viewportWidth: Int, viewportHeight: Int) {
                if (!isBridgeOriginAllowed(tabId)) return
                // CSS pxとして現実的な範囲に限る。left+width等のInt溢れも防ぐ。
                if (width !in 1..MAX_BRIDGE_SIZE || height !in 1..MAX_BRIDGE_SIZE ||
                    viewportWidth !in 1..MAX_BRIDGE_SIZE || viewportHeight !in 1..MAX_BRIDGE_SIZE ||
                    left !in -MAX_BRIDGE_SIZE..MAX_BRIDGE_SIZE ||
                    top !in -MAX_BRIDGE_SIZE..MAX_BRIDGE_SIZE
                ) return
                val scaleX = targetWebView.width.toFloat() / viewportWidth.toFloat()
                val scaleY = targetWebView.height.toFloat() / viewportHeight.toFloat()
                if (scaleX <= 0f || scaleY <= 0f) return
                val location = IntArray(2)
                targetWebView.getLocationOnScreen(location)
                val localLeft = kotlin.math.round(left * scaleX).toInt()
                val localTop = kotlin.math.round(top * scaleY).toInt()
                val localRight = kotlin.math.round((left + width) * scaleX).toInt()
                val localBottom = kotlin.math.round((top + height) * scaleY).toInt()
                val clippedLeft = localLeft.coerceIn(0, targetWebView.width)
                val clippedTop = localTop.coerceIn(0, targetWebView.height)
                val clippedRight = localRight.coerceIn(0, targetWebView.width)
                val clippedBottom = localBottom.coerceIn(0, targetWebView.height)
                if (clippedRight > clippedLeft && clippedBottom > clippedTop) {
                    boundsLimiter.offer(
                        VideoBounds(
                            location[0] + clippedLeft,
                            location[1] + clippedTop,
                            location[0] + clippedRight,
                            location[1] + clippedBottom
                        )
                    )
                }
            }
        }, VIDEO_BOUNDS_BRIDGE_NAME)
        // HTML5 video/audioの再生状態をAndroid MediaSessionへ通知する。ActivityはWeakReferenceで保持し、
        // WebViewRegistryからActivityへの強参照を作らない。任意のJava/Kotlin APIは公開しない。
        val activityRef = WeakReference(context as? MainActivity)
        val mediaLimiter = bridgeRateLimiter<MediaBridgeEvent>(
            tabId, targetWebView, MEDIA_BRIDGE_MIN_INTERVAL_MS, MEDIA_BRIDGE_DEDUPE_WINDOW_MS
        ) { event ->
            activityRef.get()?.runOnUiThread {
                when (event) {
                    is MediaBridgeEvent.Play -> activityRef.get()?.onWebMediaPlay(event.title, event.url)
                    MediaBridgeEvent.Pause -> activityRef.get()?.onWebMediaPause()
                    MediaBridgeEvent.Ended -> activityRef.get()?.onWebMediaEnded()
                }
            }
        }
        val pipLimiter = bridgeRateLimiter<Unit>(
            tabId, targetWebView, PIP_BRIDGE_DEDUPE_WINDOW_MS, PIP_BRIDGE_DEDUPE_WINDOW_MS
        ) {
            activityRef.get()?.runOnUiThread {
                activityRef.get()?.requestWebMediaPictureInPicture()
            }
        }
        addJavascriptInterface(object {
            @JavascriptInterface
            fun onMediaPlay(title: String?, url: String?) {
                if (!isBridgeOriginAllowed(tabId)) return
                // 制御文字はMediaSession表示を壊すため落とし、長さも制限する。
                val safeTitle = title?.filterNot { it.isISOControl() }?.take(200)
                val safeUrl = url?.takeIf { UrlPolicy.isHttpsUrl(it) }?.take(2048)
                mediaLimiter.offer(MediaBridgeEvent.Play(safeTitle, safeUrl))
            }

            @JavascriptInterface
            fun onMediaPause() {
                if (!isBridgeOriginAllowed(tabId)) return
                mediaLimiter.offer(MediaBridgeEvent.Pause)
            }

            @JavascriptInterface
            fun onMediaEnded() {
                if (!isBridgeOriginAllowed(tabId)) return
                mediaLimiter.offer(MediaBridgeEvent.Ended)
            }

            /** YouTubeのdocument-start scriptが参照する、ユーザーが選んだ現在の再生速度。 */
            @JavascriptInterface
            fun getPlaybackRate(): Float = youtubePlaybackRate

            @JavascriptInterface
            fun requestPictureInPicture() {
                if (!isPipBridgeOriginAllowed(tabId)) return
                pipLimiter.offer(Unit)
            }
        }, VIDEO_MEDIA_BRIDGE_NAME)
        installYoutubeServiceWorkerBlocker()
        webViewClient = SecureClient(tabId)
        webChromeClient = SecureChromeClient(tabId)
        // 広告ブロックのトグルは広告層だけを止める。メディア通知・自動再開・速度維持は動画機能側として常時有効。
        // document-start scriptはWebView生成時に登録されるため、切替は新規タブから反映される。
        adDocumentStartSupported = AdBlockInjector.inject(
            this,
            if (settings.adBlockingEnabled) AdBlockInjector.Layers() else AdBlockInjector.Layers.ALL_OFF,
            settings.shortsAutoAdvance
        )
        if (YOUTUBE_SAVE_DATA && settings.adBlockingEnabled && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    this, YOUTUBE_SAVE_DATA_SCRIPT, setOf("https://youtube.com", "https://*.youtube.com")
                )
            }.onFailure { CrashDiagnostics.record("save_data_unsupported", it.javaClass.simpleName) }
        }
        setDownloadListener(SecureDownloadListener(tabId))
        setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                entries[tabId]?.callbacks?.onPageInteraction()
            }
            false
        }
        setOnLongClickListener {
            val url = when (hitTestResult.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                WebView.HitTestResult.IMAGE_TYPE -> hitTestResult.extra
                else -> null
            }
            if (!url.isNullOrBlank()) entries[tabId]?.callbacks?.onLinkLongPressed(url)
            false
        }
    }

    /**
     * `121e47b`で使用していた暗色化構成。
     *
     * WebView標準のAlgorithmic Darkening／Force Darkは全画面custom video surfaceにも及び得る。
     * そのため動画文書では、動画サイト暗色化設定がONでも標準暗色化を常に停止する。ページ本文だけの
     * CSS反転は別途許可し、`video`の二重反転で映像そのものを常に正常色に保つ。切替に伴うreloadはしない。
     */
    private fun configure(
        view: WebView,
        settings: BrowserSettings,
        videoPage: Boolean,
        documentIsAlreadyDark: Boolean = false,
        url: String = ""
    ) {
        view.settings.javaScriptEnabled = settings.javascriptEnabled
        val allowPlatformDarkening = shouldApplyPlatformDarkening(settings, videoPage, documentIsAlreadyDark, url)
        // targetSdk 35ではJetpack WebKitのAlgorithmic Darkeningが後方互換を担う。
        // Force Dark系は旧targetSdk向けで、動画surfaceを含む描画経路へ副作用を持ち得るため使わない。
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, allowPlatformDarkening)
        }
        CrashDiagnostics.record(
            "dark_mode_configured",
            "engine=legacy_121e47b\nforceRequested=${settings.forceDarkPages}\nvideoPage=$videoPage\ndocumentIsAlreadyDark=$documentIsAlreadyDark\nmanualExclusion=${isDarkModeExcluded(settings, url)}\nplatformDarkening=$allowPlatformDarkening"
        )
    }

    /** video surfaceの全画面合成を反転しないため、標準暗色化は動画文書では常に無効にする。 */
    private fun shouldApplyPlatformDarkening(
        settings: BrowserSettings,
        videoPage: Boolean,
        documentIsAlreadyDark: Boolean = false,
        url: String = ""
    ): Boolean = settings.forceDarkPages && !videoPage && !documentIsAlreadyDark &&
        !isDarkModeExcluded(settings, url)

    /** 設定したexample.comはwww・任意サブドメインを含め、host境界をまたいで誤一致しない。 */
    private fun isDarkModeExcluded(settings: BrowserSettings, url: String): Boolean =
        UrlPolicy.hostMatchesAnyConfigured(UrlPolicy.hostOf(url), settings.darkModeExcludedHosts)

    /**
     * `<video>`の実符号化サイズを監視し、PiP用に横長・縦長をActivityへ通知する。
     * DOM変更・metadata・resize・再生開始のいずれでも再評価し、同じサイズはページ側で重複通知しない。
     */
    private fun installVideoDimensionsReporter(view: WebView) {
        view.evaluateJavascript(VIDEO_DIMENSIONS_REPORTER_SCRIPT, null)
    }

    /**
     * YouTube originだけでPiP阻害を解除し、広告遮断がONなら動画応答内の広告メタデータも
     * document start時から除去する。動画バイト列・認証Cookie・URL遷移には触れない。
     */
    private fun ensureYoutubePictureInPictureScript(entry: Entry) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            CrashDiagnostics.record("youtube_pip_unlock_unsupported", "reason=document_start_api_unavailable")
            return
        }
        val originRules = setOf(
            "https://youtube.com", "https://*.youtube.com",
            "https://youtube-nocookie.com", "https://*.youtube-nocookie.com"
        )
        if (entry.youtubePictureInPictureScriptHandler == null) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(entry.webView, YOUTUBE_PIP_UNLOCK_SCRIPT, originRules)
            }.onSuccess { handler ->
                entry.youtubePictureInPictureScriptHandler = handler
                CrashDiagnostics.record("youtube_pip_unlock_ready", "documentStart=true")
            }.onFailure { throwable ->
                CrashDiagnostics.record("youtube_pip_unlock_unsupported", "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}")
            }
        }
    }

    /**
     * YouTube/GoogleVideo のService Worker経由スクリプトをWebView側で遮断する。
     * SWの通常キャッシュや動画本体を一括遮断せず、SWスクリプト相当のURLだけを対象にする。
     */
    private fun installYoutubeServiceWorkerBlocker() {
        runCatching {
            val controller = ServiceWorkerControllerCompat.getInstance()
            controller.setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url.toString()
                    // Service Worker経由の取得はページ側fetch/XHRフックを迂回するため、
                    // 広告配信ドメインへの通信はここでも止める（広告トグルONのタブがある場合）。
                    // SW経由はタブを特定できないため、分類が付くURLだけに絞る
                    // （計測・タグ配信はUrlPolicy側で対象外になっている）。
                    val swCategory = UrlPolicy.adNetworkCategory(url)
                    if (swCategory != null && entries.values.any { it.adBlockingEnabled }) {
                        recordAdNetworkBlocked(swCategory, "service_worker")
                        return blockedAdResponse()
                    }
                    return if (UrlPolicy.isYoutubeServiceWorkerUrl(url)) {
                        WebResourceResponse("text/javascript", "utf-8", "".byteInputStream())
                    } else {
                        null
                    }
                }
            })
            CrashDiagnostics.record("youtube_service_worker_block_ready", "enabled=true")
        }.onFailure { throwable ->
            CrashDiagnostics.record(
                "youtube_service_worker_block_unavailable",
                "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}"
            )
        }
    }

    private inner class SecureClient(private val tabId: String) : WebViewClientCompat() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (!request.isForMainFrame) return false
            if (!UrlPolicy.isHttpOrHttpsUrl(url)) {
                val fallback = intentFallbackUrl(url)
                if (fallback != null) entries[tabId]?.callbacks?.onHttpsUpgrade(fallback)
                else entries[tabId]?.callbacks?.onExternalAppRequested(url)
                return true
            }
            val secureUrl = UrlPolicy.upgradeToHttps(url)
            return when {
                secureUrl == null -> {
                    entries[tabId]?.callbacks?.onBlockedNavigation(url)
                    true
                }
                secureUrl != url -> {
                    entries[tabId]?.callbacks?.onHttpsUpgrade(secureUrl)
                    true
                }
                else -> false
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val entry = entries[tabId] ?: return null

            if (request.isForMainFrame) entry.rearmPageLifecycle(request.url.toString())
            // 広告配信ドメインへのサブリソース通信を止める。ページ側フックを
            // 迂回する広告iframe/スクリプト/画像の経路。メインフレーム遷移は止めない。
            // 対象はYouTube文書内のサブリソースだけに絞る。全ページで止めると
            // Google検索等でも計測・広告スクリプトが欠けて、読み込み待ちや
            // ロボット確認を誘発する疑いがあるため（広告が出ない状態はYouTube側で保つ）。
            if (!request.isForMainFrame && entry.adBlockingEnabled &&
                UrlPolicy.isYoutubeUrl(entry.activeDocumentUrl, includeNoCookie = true)
            ) {
                UrlPolicy.adNetworkCategory(request.url.toString())?.let { category ->
                    recordAdNetworkBlocked(category, "webview")
                    return blockedAdResponse()
                }
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            // SPA遷移は同じ文書のままなので、PiP外なら寸法偽装をここで必ず解除する。
            forceReleasePipViewportSpoofIfNotInPip(view)
            if (!UrlPolicy.isHttpsUrl(url)) return
            val entry = entries[tabId] ?: return
            // YouTube等のSPAはmain-frame loadを発生させずURLだけをhistory APIで更新する。
            // 共有・アドレスバー・renderer再作成用のタブURLをここで最新化する。
            entry.loadedUrl = url
            entry.activeDocumentUrl = url
            configure(
                view,
                entry.settings,
                UrlPolicy.isVideoPlaybackUrl(url),
                false,
                url
            )
            entry.callbacks.onVisitedHistory(tabId, url)
            notifyHistoryState(tabId, view)
            completeBackNavigation(tabId, entry, view)
        }

        override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
            super.onScaleChanged(view, oldScale, newScale)
            // getScale()はWeb rendererとUI threadの競合で不正確なため、変更callbackの値を保持する。
            entries[tabId]?.pageScale = newScale.takeIf { it.isFinite() && it > 0f } ?: 1f
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            CrashDiagnostics.recordWebViewNavigation(url)
            // 通常遷移でもPiP外なら旧文書の寸法偽装を解除しておく
            // （新文書は偽装OFFで始まるが、遷移が戻る/失敗する経路でも残さない）。
            forceReleasePipViewportSpoofIfNotInPip(view)
            // 新しい文書では前ページの再生状態を引き継がない（動画以外での真っ黒PiP防止）。
            (context as? MainActivity)?.onWebDocumentChanged()
            val entry = entries[tabId]
            entry?.documentIsAlreadyDark = false
            entry?.activeDocumentUrl = url
            entry?.rearmPageLifecycle(url)
            view.setBackgroundColor(android.graphics.Color.BLACK)
            // 121e47bと同じく、遷移先が動画文書かどうかに応じて標準暗色化を再設定する。
            entry?.let {
                configure(view, it.settings, UrlPolicy.isVideoPlaybackUrl(url), url = url)
                // commit可視化まで待つとbodyの初期白背景が一瞬現れることがあるため、開始時にも適用する。
            }
            installVideoDimensionsReporter(view)
            if (!adDocumentStartSupported) {
                // document-start未対応端末向け。初回応答には間に合わないが、
                // SPA遷移以降のplayer応答と自動再開・寸法偽装は効かせる。
                val layers = if (entry?.adBlockingEnabled == true) {
                    AdBlockInjector.Layers()
                } else {
                    AdBlockInjector.Layers.ALL_OFF
                }
                view.evaluateJavascript(AdBlockInjector.fallbackScript(layers, entry?.settings?.shortsAutoAdvance ?: true), null)
            }
            entry?.callbacks?.onPageStarted(tabId, url)
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            val entry = entries[tabId]
            // 121e47bの暗色化経路を、動画上書き設定を含めて初回可視化時から適用する。
            super.onPageCommitVisible(view, url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            val entry = entries[tabId] ?: return
            // FulgurisがYouTube/キャッシュ復帰で行うのと同じく、progress=100の最初の完了だけを
            // 採用する。重複したonPageFinishedでCSS注入・Cookie flush・履歴通知を繰り返さない。
            if (!entry.tryCompletePageLifecycle(view.progress)) {
                CrashDiagnostics.record("page_finished_skipped", "url=$url\\nprogress=${view.progress}")
                return
            }
            if (UrlPolicy.isVideoPlaybackUrl(url)) recordVideoViewportMetrics(view, url, entry)
            scheduleCookieFlush(view, entry)
            entry.callbacks.onPageFinished(tabId, url, view.title)
            notifyHistoryState(tabId, view)
            // SPA以外ではonPageFinishedを履歴遷移完了の保険として扱う。ただし、連打で既に
            // 次の戻る要求へ進んだ後の古いcallbackでは、その新しい要求を完了扱いにしない。
            if (entry.activeDocumentUrl == url) completeBackNavigation(tabId, entry, view)
        }


        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
            handler.cancel() // 証明書エラーを無視して接続することは絶対にしない。
            entries[tabId]?.callbacks?.onSslError(error.url)
        }

        /**
         * WebViewの既定interstitialへ進ませず、危険ページでは直前の安全な文書へ戻す。
         * falseを渡すことで、個人利用・最小通信の方針に合わせてこの判定を報告しない。
         */
        override fun onSafeBrowsingHit(
            view: WebView,
            request: WebResourceRequest,
            threatType: Int,
            callback: SafeBrowsingResponseCompat
        ) {
            CrashDiagnostics.record("webview_safe_browsing_blocked", "threatType=$threatType")
            when {
                WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_RESPONSE_BACK_TO_SAFETY) -> {
                    callback.backToSafety(false)
                    entries[tabId]?.callbacks?.onNotice("安全でない可能性があるページをブロックしました。")
                }
                WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_RESPONSE_SHOW_INTERSTITIAL) -> {
                    // 古いWebViewでは、Chromium標準の警告画面を表示して利用者に判断を委ねる。
                    callback.showInterstitial(false)
                }
                else -> {
                    // 応答APIが不完全な実装では、既定の警告を試みる。失敗時もアプリ本体は落とさない。
                    runCatching { callback.showInterstitial(false) }
                }
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            // 同じURLを即時に再生成すると、壊れたページ・メモリ不足でレンダラーが再度落ちる無限ループになる。
            // 既に描画プロセスを失ったWebViewには loadUrl/clearHistory/stopLoading を実行せず、destroyだけを行う。
            val entry = entries.remove(tabId)
            entry?.isActive = false
            entry?.cookieFlushRunnable?.let(view::removeCallbacks)
            entry?.cookieFlushRunnable = null
            // native hostへ接続済みでも、終了済みrendererを親に残さない。
            (view.parent as? ViewGroup)?.removeView(view)
            val callbacks = entry?.callbacks ?: BrowserWebCallbacks.Empty
            CrashDiagnostics.recordWebViewRendererGone(detail.didCrash(), detail.rendererPriorityAtExit())
            runCatching { view.destroy() }
            callbacks.onRendererGone(tabId)
            return true
        }
    }

    private inner class SecureChromeClient(private val tabId: String) : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, title: String) {
            entries[tabId]?.callbacks?.onTitle(tabId, title)
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            entries[tabId]?.callbacks?.onProgress(tabId, newProgress)
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            entries[tabId]?.callbacks?.onShowFullscreen(view, callback)
        }

        override fun onHideCustomView() {
            entries[tabId]?.callbacks?.onHideFullscreen()
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            val resources = request.resources.toSet()
            entries[tabId]?.callbacks?.onWebPermissionRequest(request.origin.toString(), resources) { accepted ->
                if (accepted) request.grant(resources.toTypedArray()) else request.deny()
            } ?: request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String,
            callback: android.webkit.GeolocationPermissions.Callback
        ) {
            entries[tabId]?.callbacks?.onGeolocationPermission(origin) { accepted ->
                callback.invoke(origin, accepted, false)
            } ?: callback.invoke(origin, false, false)
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
            if (!isUserGesture) return false // 自動ポップアップは拒否する。
            val current = entries[tabId] ?: return false
            // target=_blankの通常リンクは、空のホームタブを作らず同じタブでリンク先へ移動する。
            val hit = view.hitTestResult
            val anchorUrl = if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) hit.extra else null
            if (!anchorUrl.isNullOrBlank() &&
                UrlPolicy.isHttpOrHttpsUrl(anchorUrl)) {
                val target = UrlPolicy.upgradeToHttps(anchorUrl)
                if (target != null) load(tabId, target) else current.callbacks.onBlockedNavigation(anchorUrl)
                return false
            }
            val newTabId = current.callbacks.onPopupRequested() ?: return false
            val popupView = createWebView(newTabId, current.settings)
            // Transportへ渡して読み込みを開始する前に、popup WebView自身の初期サイズを確定する。
            // WRAP_CONTENT/未測定のままGoogleのJSにviewportを読ませない。
            popupView.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            configure(popupView, current.settings, false)
            // 新規ウィンドウの WebView を、そのまま新しいタブへ接続する。
            // 空文字を loadedUrl に入れると Compose 再構成時に読み込み状態が不整合になるため null を維持する。
            entries[newTabId] = Entry(
                webView = popupView,
                callbacks = current.callbacks,
                settings = current.settings,
            )
            (resultMsg.obj as? WebView.WebViewTransport)?.webView = popupView
            // Google Images等はTransport受領直後にviewportを読む。親へ追加される前の
            // 0x0状態でsendToTarget()すると、後からサイズが確定してもdialogのCSSが
            // 再計算されないため、次のUI loopまで遅延させる。
            popupView.post {
                if (popupView.parent == null && view.width > 0 && view.height > 0) {
                    popupView.measure(
                        View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY)
                    )
                    popupView.layout(0, 0, view.width, view.height)
                }
                resultMsg.sendToTarget()
            }
            return true
        }
    }

    private inner class SecureDownloadListener(private val tabId: String) : DownloadListener {
        override fun onDownloadStart(
            url: String, userAgent: String, contentDisposition: String,
            mimeType: String, contentLength: Long
        ) {
            if (!UrlPolicy.isHttpsUrl(url)) {
                entries[tabId]?.callbacks?.onBlockedNavigation(url)
                return
            }
            val entry = entries[tabId] ?: return
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            entry.callbacks.onDownloadRequested(
                BrowserDownloadRequest(
                    url = url,
                    fileName = fileName,
                    mimeType = mimeType,
                    userAgent = userAgent,
                    cookie = CookieManager.getInstance().getCookie(url),
                    // 一部の配布サイトはRefererを要求するため、リンクを押したページのHTTPS URLも渡す。
                    referer = entry.webView.url?.takeIf(UrlPolicy::isHttpsUrl)
                )
            )
        }
    }

    private data class Entry(
        val webView: WebView,
        var loadedUrl: String? = null,
        var youtubePictureInPictureScriptHandler: ScriptHandler? = null,
        var cookieFlushRunnable: Runnable? = null,
        var callbacks: BrowserWebCallbacks = BrowserWebCallbacks.Empty,
        var settings: BrowserSettings = BrowserSettings(),
        /** PageCommitVisible後に読んだ、ページ自身の暗色テーマ状態。遷移・ホーム復帰では必ずfalseへ戻す。 */
        @Volatile var documentIsAlreadyDark: Boolean = false,
        /** about:blank完了まで、停止済みの旧HTTPS文書callbackをUIへ渡さない。 */
        @Volatile var activeDocumentUrl: String? = null,
        /** ブリッジのオリジン判定キャッシュ（URL to HTTPS文書のhost）。URLが変われば再判定する。 */
        @Volatile var bridgeOriginCache: Pair<String, String?>? = null,
        /** onScaleChangedで受け取るWebViewの最新拡大率。初期値は標準倍率。 */
        @Volatile var pageScale: Float = 1f,
        @Volatile var adBlockingEnabled: Boolean = true,
        @Volatile var isActive: Boolean = true,
        @Volatile private var backNavigationInFlight: Boolean = false,
        @Volatile private var queuedBackRequests: Int = 0,
        @Volatile private var lifecycleUrl: String? = null,
        @Volatile private var pageFinishedDone: Boolean = false
    ) {
        /**
         * Fulguris WebPageClientの`onPageFinishedDone`再armに相当する最小状態。
         * `shouldInterceptRequest`からも呼ばれるため、UI状態やWebView本体には触れない。
         */
        @Synchronized
        fun rearmPageLifecycle(url: String) {
            lifecycleUrl = url
            pageFinishedDone = false
        }

        /** `progress == 100`の最初のonPageFinishedだけを後処理に通す。 */
        @Synchronized
        fun tryCompletePageLifecycle(progress: Int): Boolean {
            if (pageFinishedDone || progress != 100) return false
            pageFinishedDone = true
            return true
        }

        /** 同一WebViewの戻る遷移を重ねず、連打分は小さく保留する。 */
        @Synchronized
        fun beginBackNavigation(): Boolean {
            if (backNavigationInFlight) {
                queuedBackRequests = (queuedBackRequests + 1).coerceAtMost(MAX_QUEUED_BACK_REQUESTS)
                return false
            }
            backNavigationInFlight = true
            return true
        }

        @Synchronized
        fun cancelBackNavigation() {
            backNavigationInFlight = false
            queuedBackRequests = 0
        }

        /** 現在の遷移が反映された後に、保留された次の一回を実行するか返す。 */
        @Synchronized
        fun completeBackNavigation(): Boolean {
            if (!backNavigationInFlight) return false
            backNavigationInFlight = false
            if (queuedBackRequests <= 0) return false
            queuedBackRequests -= 1
            return true
        }

        companion object {
            private const val MAX_QUEUED_BACK_REQUESTS = 12
        }
    }

    /** Cookie書込みをページ完了ごとに同期実行せず、連続遷移をまとめてから一度だけ行う。 */
    private fun scheduleCookieFlush(view: WebView, entry: Entry) {
        entry.cookieFlushRunnable?.let(view::removeCallbacks)
        val runnable = Runnable {
            entry.cookieFlushRunnable = null
            if (entry.isActive) runCatching { CookieManager.getInstance().flush() }
        }
        entry.cookieFlushRunnable = runnable
        view.postDelayed(runnable, COOKIE_FLUSH_DEBOUNCE_MS)
    }

    /** FulgurisのGoogle Translate URL経路。中国語だけは地域を含む完全タグを渡す。 */
    private fun googleTranslateUrl(sourceUrl: String): String? {
        val source = runCatching { Uri.parse(sourceUrl) }.getOrNull() ?: return null
        if (!UrlPolicy.isHttpsUrl(sourceUrl) || source.host.isNullOrBlank()) return null
        val locale = Locale.getDefault()
        val targetLanguage = if (locale.language.equals("zh", ignoreCase = true)) {
            locale.toLanguageTag()
        } else {
            locale.language.ifBlank { "en" }
        }
        return Uri.Builder()
            .scheme("https")
            .authority("translate.google.com")
            .appendPath("translate")
            .appendQueryParameter("sl", "auto")
            .appendQueryParameter("tl", targetLanguage)
            .appendQueryParameter("u", sourceUrl)
            .build()
            .toString()
    }

    private fun intentFallbackUrl(url: String): String? = runCatching {
        val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
        intent.getStringExtra("browser_fallback_url")?.let(UrlPolicy::upgradeToHttps)
    }.getOrNull()

    /** 動画ページの映像面と重なり要素の実寸を診断ログに残す。 */
    private fun recordVideoViewportMetrics(view: WebView, url: String, entry: Entry) {
        view.evaluateJavascript(VIDEO_VIEWPORT_METRICS_SCRIPT) { raw ->
            val metrics = runCatching { JSONTokener(raw ?: "\"\"").nextValue() as? String }.getOrNull().orEmpty()
            if (metrics.isNotBlank()) {
                CrashDiagnostics.record(
                    "youtube_viewport_metrics",
                    "host=${UrlPolicy.hostOf(url).orEmpty()}\nwebViewWidth=${view.width}\nwebViewHeight=${view.height}\nscrollX=${view.scrollX}\nscrollY=${view.scrollY}\nscale=${entry.pageScale}\n$metrics"
                )
            }
        }
    }

    private companion object {
        const val VIDEO_DIMENSIONS_BRIDGE_NAME = "TotoBrowserVideoDimensions"
        const val VIDEO_BOUNDS_BRIDGE_NAME = "TotoBrowserVideoBounds"
        const val VIDEO_MEDIA_BRIDGE_NAME = "TotoMediaBridge"

        // ブリッジ通知の最小間隔・抑制窓。根拠はブリッジ登録箇所のコメント参照。
        const val DIMENSIONS_BRIDGE_MIN_INTERVAL_MS = 100L
        const val BOUNDS_BRIDGE_MIN_INTERVAL_MS = 50L
        const val MEDIA_BRIDGE_MIN_INTERVAL_MS = 200L
        const val MEDIA_BRIDGE_DEDUPE_WINDOW_MS = 1_000L
        const val PIP_BRIDGE_DEDUPE_WINDOW_MS = 1_000L

        /** boundsブリッジのCSS px入力上限（座標・寸法・viewport共通）。 */
        const val MAX_BRIDGE_SIZE = 32_768

        private val FULLSCREEN_TAP_ARM_SCRIPT = """
            (function(){
              try{
                var d=document;
                if(d.fullscreenElement||d.webkitFullscreenElement) return 'already';
                // ショートは全画面にすると映像が消えることがあるため、通常表示のPiPに任せる
                if(/^\/shorts\//.test(location.pathname)) return 'shorts';
                var vids=Array.prototype.slice.call(d.querySelectorAll('video'));
                var v=vids.find(function(x){return !x.paused&&!x.ended;})||vids[0];
                if(!v) return 'none';
                window.__totoFsTarget=(v.closest&&(v.closest('.html5-video-player')||v.closest('#player-container-id')))||v;
                if(!window.__totoFsInstalled){
                  window.__totoFsInstalled=true;
                  var handler=function(e){
                    if(!window.__totoFsArmUntil||Date.now()>window.__totoFsArmUntil) return;
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    if((e.type==='touchend'||e.type==='pointerup'||e.type==='click')&&!window.__totoFsDone){
                      window.__totoFsDone=true;
                      var t=window.__totoFsTarget;
                      try{
                        var fn=t.requestFullscreen||t.webkitRequestFullscreen;
                        var p=fn&&fn.call(t);
                        if(p&&p.catch)p.catch(function(){});
                      }catch(_e){}
                    }
                  };
                  ['pointerdown','pointerup','touchstart','touchend','mousedown','mouseup','click'].forEach(function(type){
                    window.addEventListener(type,handler,{capture:true,passive:false});
                  });
                }
                window.__totoFsDone=false;
                window.__totoFsArmUntil=Date.now()+800;
                return 'armed';
              }catch(e){return 'error';}
            })();
        """.trimIndent()

        const val COOKIE_FLUSH_DEBOUNCE_MS = 750L

        // Brave Android PR #28593と同じく、YouTubeのページ側PiP阻害フラグを最小限だけ無効化する。
        // config未生成・対応外構造ではno-opとし、複数回のSPA遷移でも追加の要素を作らない。
        val VIDEO_DIMENSIONS_REPORTER_SCRIPT = """
            (function(){
              if(window.__totoBrowserVideoDimensionsReporter) return;
              window.__totoBrowserVideoDimensionsReporter=true;
              var last='';
              function bestVideo(){
                var videos=Array.prototype.slice.call(document.querySelectorAll('video'));
                videos.sort(function(a,b){
                  var as=(a.videoWidth||0)*(a.videoHeight||0),bs=(b.videoWidth||0)*(b.videoHeight||0);
                  if(!a.paused) as+=1000000000;
                  if(!b.paused) bs+=1000000000;
                  return bs-as;
                });
                return videos[0];
              }
              function report(){
                var video=bestVideo();
                if(!video || !video.videoWidth || !video.videoHeight) return;
                var value=video.videoWidth+'x'+video.videoHeight;
                if(value!==last){
                  last=value;
                  try{window.TotoBrowserVideoDimensions.report(video.videoWidth,video.videoHeight);}catch(_e){}
                }
                try{
                  var rect=video.getBoundingClientRect();
                  var root=document.documentElement||document.body;
                  var vw=Math.max(1,window.innerWidth||root.clientWidth||1);
                  var vh=Math.max(1,window.innerHeight||root.clientHeight||1);
                  var key=[Math.round(rect.left),Math.round(rect.top),Math.round(rect.width),Math.round(rect.height),Math.round(vw),Math.round(vh)].join(',');
                  if(rect.width>0 && rect.height>0 && key!==window.__totoLastVideoBounds){
                    window.__totoLastVideoBounds=key;
                    window.TotoBrowserVideoBounds.report(
                      Math.round(rect.left),
                      Math.round(rect.top),
                      Math.round(rect.width),
                      Math.round(rect.height),
                      Math.round(vw),
                      Math.round(vh)
                    );
                  }
                }catch(_e){}
              }
              function track(video){
                if(!video || video.__totoBrowserDimensionsTracked) return;
                video.__totoBrowserDimensionsTracked=true;
                ['loadedmetadata','resize','playing','loadeddata','canplay'].forEach(function(name){video.addEventListener(name,report,{passive:true});});
              }
              // YouTubeは再生中もDOMを頻繁に書き換えるため、変更通知は1フレームに1回へまとめる。
              var scheduled=false;
              function scheduleScan(){
                if(scheduled) return;
                scheduled=true;
                requestAnimationFrame(function(){scheduled=false;document.querySelectorAll('video').forEach(track);report();});
              }
              function scan(){document.querySelectorAll('video').forEach(track);report();}
              scan();
              window.addEventListener('resize',report,{passive:true});
              window.addEventListener('scroll',report,{passive:true,capture:true});
              if(window.visualViewport){
                visualViewport.addEventListener('resize',report,{passive:true});
                visualViewport.addEventListener('scroll',report,{passive:true});
              }
              new MutationObserver(scheduleScan).observe(document.documentElement||document,{subtree:true,childList:true});
            })();
        """.trimIndent()

        // uBlock Originの現行YouTube規則（adPlacements/adSlots/playerAds/Shorts）を、
        // WebViewで利用可能なdocument-start JavaScriptへ最小限に翻訳した組込み補助。
        // 通常動画の応答はJSON全走査をせずキー名だけを無効化し、Shortsだけで広告entryを解析する。
        val YOUTUBE_PIP_UNLOCK_SCRIPT = """
            (function(){
              function modifyYtcfgFlags(){
                try{
                  if(!window.ytcfg || typeof window.ytcfg.get!=='function') return;
                  var config=window.ytcfg.get('WEB_PLAYER_CONTEXT_CONFIGS');
                  config=config&&config.WEB_PLAYER_CONTEXT_CONFIG_ID_MWEB_WATCH;
                  if(!config || typeof config.serializedExperimentFlags!=='string') return;
                  var flags=config.serializedExperimentFlags;
                  var replacements=[
                    ['html5_picture_in_picture_blocking_ontimeupdate=true','html5_picture_in_picture_blocking_ontimeupdate=false'],
                    ['html5_picture_in_picture_blocking_onresize=true','html5_picture_in_picture_blocking_onresize=false'],
                    ['html5_picture_in_picture_blocking_document_fullscreen=true','html5_picture_in_picture_blocking_document_fullscreen=false'],
                    ['html5_picture_in_picture_blocking_standard_api=true','html5_picture_in_picture_blocking_standard_api=false'],
                    ['html5_picture_in_picture_logging_onresize=true','html5_picture_in_picture_logging_onresize=false']
                  ];
                  replacements.forEach(function(pair){flags=flags.replace(pair[0],pair[1]);});
                  config.serializedExperimentFlags=flags;
                }catch(_e){}
              }
              function unlock(video){
                if(!video) return;
                try{video.disablePictureInPicture=false;}catch(_e){}
                try{video.removeAttribute('disablePictureInPicture');}catch(_e){}
              }
              function unlockAll(){document.querySelectorAll('video').forEach(unlock);}
              // YouTubeのページ側PiPボタンをAndroid Activity PiPへ橋渡しする。
              function bridgePictureInPicture(){
                try{
                  if(window.TotoMediaBridge && typeof window.TotoMediaBridge.requestPictureInPicture==='function'){
                    window.TotoMediaBridge.requestPictureInPicture();
                    return true;
                  }
                }catch(_e){}
                return false;
              }
              // YouTubeのHTML5 PiP APIだけに依存しない。プレーヤーのPiPボタン自体をcapture段階で捕捉し、Android Activity PiPへ直接渡す。
              function isPictureInPictureButton(node){
                if(!node || !node.closest) return false;
                return !!node.closest(
                  '.ytp-pip-button,' +
                  'button[aria-label*="Picture-in-picture"],' +
                  'button[aria-label*="picture-in-picture"],' +
                  'button[aria-label*="ピクチャー イン ピクチャー"],' +
                  'button[aria-label*="ピクチャーインピクチャー"],' +
                  'button[data-tooltip-text*="Picture-in-picture"],' +
                  'button[data-tooltip-text*="ピクチャー"]'
                );
              }
              if(!window.__totoBrowserDirectPipButtonBridge){
                document.addEventListener('click',function(event){
                  if(!isPictureInPictureButton(event.target)) return;
                  if(bridgePictureInPicture()){
                    event.preventDefault();
                    event.stopImmediatePropagation();
                  }
                },true);
                document.addEventListener('pointerup',function(event){
                  if(!isPictureInPictureButton(event.target)) return;
                  if(bridgePictureInPicture()){
                    event.preventDefault();
                    event.stopImmediatePropagation();
                  }
                },true);
                window.__totoBrowserDirectPipButtonBridge=true;
              }
              try{
                var originalRequestPictureInPicture = HTMLVideoElement.prototype.requestPictureInPicture;
                if(typeof originalRequestPictureInPicture==='function' &&
                   !HTMLVideoElement.prototype.__totoBrowserPipBridge){
                  Object.defineProperty(HTMLVideoElement.prototype,'requestPictureInPicture',{
                    configurable:true,
                    writable:true,
                    value:function(){
                      if(bridgePictureInPicture()) return Promise.resolve();
                      return originalRequestPictureInPicture.apply(this,arguments);
                    }
                  });
                  HTMLVideoElement.prototype.__totoBrowserPipBridge=true;
                }
              }catch(_e){}

              function startVideos(){
                unlockAll();
                var root=document.documentElement||document;
                new MutationObserver(function(records){
                  records.forEach(function(record){
                    if(record.type==='attributes' && record.target && record.target.tagName==='VIDEO') unlock(record.target);
                    record.addedNodes&&record.addedNodes.forEach(function(node){
                      if(node.nodeType!==1) return;
                      if(node.tagName==='VIDEO') unlock(node);
                      if(node.querySelectorAll) node.querySelectorAll('video').forEach(unlock);
                    });
                  });
                }).observe(root,{subtree:true,childList:true,attributes:true,attributeFilter:['disablepictureinpicture']});
              }
              modifyYtcfgFlags();
              if(!window.ytcfg){
                document.addEventListener('load',function(event){
                  if(event.target&&event.target.tagName==='SCRIPT') modifyYtcfgFlags();
                },true);
              }
              if(document.readyState==='loading') document.addEventListener('DOMContentLoaded',startVideos,{once:true}); else startVideos();
            })();
        """.trimIndent()
        /** 広告通信の遮断応答。空の204で、ページ側の読み込み失敗ハンドラを騒がせない。 */
        fun blockedAdResponse(): WebResourceResponse =
            WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), "".byteInputStream())

        // 指定101リストのyoutube.com/m.youtube.com専用cosmetic規則だけを固定適用する。
        // #player、video、ytm-player、grid/layoutコンテナは意図的に含めない。
        val DEEP_DARK_CSS = "html{background:#000!important;color-scheme:dark!important}" +
            "body{background:#fff!important;color:#111!important;filter:invert(1) hue-rotate(180deg)!important}" +
            "img,canvas,iframe,svg,picture,object,embed{filter:invert(1) hue-rotate(180deg)!important}" +
            "video,video::-webkit-media-controls-panel,video::-webkit-media-controls-enclosure{filter:invert(1) hue-rotate(180deg)!important}" +
            "input,textarea,select{background:#e8e8e8!important;color:#111!important}"
        // Google動画タブを含む動画文書で、映像面と重なり要素を実寸診断する。
        val VIDEO_VIEWPORT_METRICS_SCRIPT = """
            (function(){
              function rect(selector){
                var e=document.querySelector(selector),r=e&&e.getBoundingClientRect();
                return r?{x:Math.round(r.x),y:Math.round(r.y),w:Math.round(r.width),h:Math.round(r.height)}:null;
              }
              return JSON.stringify({
                innerWidth:window.innerWidth,
                clientWidth:document.documentElement.clientWidth,
                scrollWidth:document.documentElement.scrollWidth,
                visualWidth:window.visualViewport?Math.round(window.visualViewport.width):null,
                visualOffsetLeft:window.visualViewport?Math.round(window.visualViewport.offsetLeft):null,
                scrollX:window.scrollX,
                documentOverflowX:getComputedStyle(document.documentElement).overflowX,
                bodyOverflowX:document.body?getComputedStyle(document.body).overflowX:null,
                leftStack:(document.elementsFromPoint?document.elementsFromPoint(1,Math.max(1,Math.min(window.innerHeight-1,160))):[]).slice(0,5).map(function(e){var s=getComputedStyle(e);return {tag:e.tagName,id:e.id,cls:(e.className&&String(e.className).slice(0,120))||'',position:s.position,z:s.zIndex,bg:s.backgroundColor};}),
                body:rect('body'),
                player:rect('#player,ytm-player'),
                video:rect('video')
              });
            })();
        """.trimIndent()
    }

}

interface BrowserWebCallbacks {
    fun onPageStarted(tabId: String, url: String)
    fun onPageFinished(tabId: String, url: String, title: String?)
    fun onVisitedHistory(tabId: String, url: String)
    fun onTitle(tabId: String, title: String)
    fun onHistoryState(tabId: String, canGoBack: Boolean, canGoForward: Boolean)
    /** 連打キューがWebView履歴を使い切った時だけ、選択中タブを独自ホームへ戻す。 */
    fun onBackHistoryExhausted(tabId: String)
    fun onProgress(tabId: String, progress: Int)
    fun onScrollPosition(tabId: String, fraction: Float)
    fun onHttpsUpgrade(url: String)
    fun onBlockedNavigation(url: String)
    fun onSslError(url: String)
    fun onRendererGone(tabId: String)
    fun onShowFullscreen(view: View, callback: WebChromeClient.CustomViewCallback)
    fun onHideFullscreen()
    fun onVideoDimensions(tabId: String, width: Int, height: Int)
    fun onVideoBounds(tabId: String, left: Int, top: Int, right: Int, bottom: Int)
    fun onWebPermissionRequest(origin: String, resources: Set<String>, reply: (Boolean) -> Unit)
    fun onGeolocationPermission(origin: String, reply: (Boolean) -> Unit)
    fun onPopupRequested(): String?
    fun onLinkLongPressed(url: String)
    fun onDownloadRequested(request: BrowserDownloadRequest)
    fun onPageArchiveReady(sourcePath: String, fileName: String)
    fun onExternalAppRequested(url: String)
    fun onPageInteraction()
    fun onNotice(message: String)

    data object Empty : BrowserWebCallbacks {
        override fun onPageStarted(tabId: String, url: String) = Unit
        override fun onPageFinished(tabId: String, url: String, title: String?) = Unit
        override fun onVisitedHistory(tabId: String, url: String) = Unit
        override fun onTitle(tabId: String, title: String) = Unit
        override fun onHistoryState(tabId: String, canGoBack: Boolean, canGoForward: Boolean) = Unit
        override fun onBackHistoryExhausted(tabId: String) = Unit
        override fun onProgress(tabId: String, progress: Int) = Unit
        override fun onScrollPosition(tabId: String, fraction: Float) = Unit
        override fun onHttpsUpgrade(url: String) = Unit
        override fun onBlockedNavigation(url: String) = Unit
        override fun onSslError(url: String) = Unit
        override fun onRendererGone(tabId: String) = Unit
        override fun onShowFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) = Unit
        override fun onHideFullscreen() = Unit
        override fun onVideoDimensions(tabId: String, width: Int, height: Int) = Unit
        override fun onVideoBounds(tabId: String, left: Int, top: Int, right: Int, bottom: Int) = Unit
        override fun onWebPermissionRequest(origin: String, resources: Set<String>, reply: (Boolean) -> Unit) = reply(false)
        override fun onGeolocationPermission(origin: String, reply: (Boolean) -> Unit) = reply(false)
        override fun onPopupRequested(): String? = null
        override fun onLinkLongPressed(url: String) = Unit
        override fun onDownloadRequested(request: BrowserDownloadRequest) = Unit
        override fun onPageArchiveReady(sourcePath: String, fileName: String) = Unit
        override fun onExternalAppRequested(url: String) = Unit
        override fun onPageInteraction() = Unit
        override fun onNotice(message: String) = Unit
    }
}
