package io.github.aaaaaisss.toto.core.url

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * アドレスバー入力の解釈。純粋ロジックとして単体テスト対象にする。
 */
object UrlPolicy {

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")
    private val WEBVIEW_VERSION_TOKEN = Regex(" Version/[0-9]+(\\.[0-9]+)*")

    /**
     * WebView既定UAからWebView痕跡（"; wv" と "Version/x.y"）だけを取り除き、
     * 通常のモバイルChrome UAに寄せる。端末名・Chrome版数は実物のまま残す
     * （偽るとClient Hints等と矛盾し、かえって不審信号になる）。
     */
    fun chromeLikeUserAgent(userAgent: String): String =
        userAgent.replace("; wv", "").replace(WEBVIEW_VERSION_TOKEN, "")

    /** 入力を遷移先URLへ変換する。URLらしくなければ検索URLにする。 */
    fun resolveInput(input: String, searchTemplate: String = "https://www.google.com/search?q=%s"): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return "about:blank"
        if (SCHEME.matches(trimmed)) return upgradeToHttps(trimmed) ?: trimmed
        if (looksLikeHost(trimmed)) return "https://$trimmed"
        return searchTemplate.format(URLEncoder.encode(trimmed, "UTF-8"))
    }

    /** http を https へ昇格する。https以外・解釈不能なら null。 */
    fun upgradeToHttps(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            "https" -> url
            "http" -> "https://" + url.substringAfter("://")
            else -> null
        }
    }

    fun hostOf(url: String?): String? =
        runCatching { URI(url ?: return null).host?.lowercase(Locale.ROOT) }.getOrNull()

    /** host が domain 自身かそのサブドメインか。 */
    fun hostMatches(host: String?, domain: String): Boolean {
        val h = host?.lowercase(Locale.ROOT) ?: return false
        val d = domain.lowercase(Locale.ROOT)
        return h == d || h.endsWith(".$d")
    }

    /** YouTube文書か。includeNoCookie / includeShortLink は用途で使い分ける。 */
    fun isYoutubeUrl(
        url: String?,
        includeNoCookie: Boolean = false,
        includeShortLink: Boolean = false,
    ): Boolean = isYoutubeHost(hostOf(url), includeNoCookie, includeShortLink)

    /** 設定値リスト（"https://www.example.com/path" 形式も可）のいずれかに host が一致するか。 */
    fun hostMatchesAnyConfigured(host: String?, configured: List<String>): Boolean {
        val h = host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return false
        return configured.any { entry ->
            val normalized = entry.trim().lowercase(Locale.ROOT)
                .removePrefix("https://").removePrefix("http://")
                .removePrefix("www.").substringBefore('/')
            normalized.isNotBlank() && hostMatches(h, normalized)
        }
    }

    /**
     * https URLか。hostの有無までは見ない接頭辞判定に留める。
     * URI.host はアンダースコアやIDN（Unicode）ホストでnullになるため、
     * ここでhost必須にすると正当な遷移まで塞いでしまう。
     * hostまで必要な場面（ブリッジのオリジン検証等）は hostOf と組み合わせる。
     */
    fun isHttpsUrl(url: String?): Boolean =
        url?.startsWith("https://", ignoreCase = true) == true

    /** http / https のどちらか。外部アプリ起動判定の振り分けに使う。 */
    fun isHttpOrHttpsUrl(url: String?): Boolean =
        url?.let {
            it.startsWith("http://", ignoreCase = true) ||
                it.startsWith("https://", ignoreCase = true)
        } == true

    /** host単位のYouTube判定。URLを再解析したくない場面（ブリッジ検証）用。 */
    fun isYoutubeHost(
        host: String?,
        includeNoCookie: Boolean = false,
        includeShortLink: Boolean = false,
    ): Boolean {
        if (hostMatches(host, "youtube.com")) return true
        if (includeNoCookie && hostMatches(host, "youtube-nocookie.com")) return true
        if (includeShortLink && host?.lowercase(Locale.ROOT) == "youtu.be") return true
        return false
    }

    /** YouTube Shorts文書か。 */
    fun isYoutubeShortsUrl(url: String?): Boolean {
        if (!isYoutubeUrl(url, includeNoCookie = true)) return false
        return pathOf(url)?.startsWith("/shorts/") == true
    }

    /** Google翻訳経由の文書か（すでに翻訳済みページの再翻訳防止）。 */
    fun isGoogleTranslateUrl(url: String?): Boolean =
        hostOf(url) == "translate.google.com" && pathOf(url) == "/translate"

    /** Google検索文書か。ccTLD（google.co.jp等）は対象外のままにする。 */
    fun isGoogleSearchUrl(url: String?): Boolean =
        hostMatches(hostOf(url), "google.com") && pathOf(url) == "/search"

    /** Google検索の動画タブか（tbm=vid / udm=7）。 */
    fun isGoogleVideoSearchUrl(url: String?): Boolean {
        if (!isGoogleSearchUrl(url)) return false
        val query = runCatching { URI(url ?: return false).rawQuery }.getOrNull().orEmpty()
        return GOOGLE_VIDEO_SEARCH_QUERY.containsMatchIn(query)
    }

    /** 動画再生文書か（暗色化と映像面の競合回避の対象）。 */
    fun isVideoPlaybackUrl(url: String?): Boolean =
        isYoutubeUrl(url, includeNoCookie = true) || isGoogleVideoSearchUrl(url)

    /**
     * YouTube/GoogleVideo のService Workerスクリプト相当URLか。
     * 以前はURL全体への部分文字列一致で、notyoutube.com/sw.js のような
     * 無関係ホストやクエリ中の文字列まで遮断していたため、hostとpathで判定する。
     */
    fun isYoutubeServiceWorkerUrl(url: String?): Boolean {
        val host = hostOf(url) ?: return false
        val path = pathOf(url) ?: return false
        if (hostMatches(host, "youtube.com")) {
            return path == "/sw.js" || path.startsWith("/service_worker")
        }
        if (hostMatches(host, "googlevideo.com")) {
            return path.endsWith(".js")
        }
        return false
    }

    /**
     * 広告配信ネットワークのURLか。ページ側fetch/XHRフックを迂回する経路
     * （Service Worker経由・広告iframe・画像/スクリプト読み込み）を
     * ネイティブ側shouldInterceptRequestで止めるための判定。
     * 対象は広告配信専用ドメインと、YouTube/Google配下の/pagead/経路だけに絞る。
     * 動画本体（googlevideo.com）やplayer API（youtubei）は対象にしない。
     * ドメイン一覧は公開されている広告配信ドメインの自前列挙で、
     * フィルターリストの規則そのものは取り込んでいない。
     */
    fun isAdNetworkUrl(url: String?): Boolean = adNetworkCategory(url) != null

    /**
     * 遮断対象なら測定用の分類名、対象外ならnull。
     * google-analytics / googletagservices は計測・タグ配信で、止めると
     * ページ側がリトライやタイムアウト待ちに入って読み込みが長引いたり、
     * Google検索でロボット確認を誘発したりする疑いがあるため対象から外した。
     * 広告そのものの配信ドメインと pagead 経路だけに絞る。
     */
    fun adNetworkCategory(url: String?): String? {
        val host = hostOf(url) ?: return null
        AD_NETWORK_DOMAINS.firstOrNull { hostMatches(host, it) }?.let { return it }
        val path = pathOf(url) ?: return null
        if (!(hostMatches(host, "youtube.com") || hostMatches(host, "google.com"))) return null
        return when {
            path.startsWith("/pagead/") -> "pagead"
            path.startsWith("/pcs/activeview") -> "activeview"
            else -> null
        }
    }

    private val AD_NETWORK_DOMAINS = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
    )

    private fun pathOf(url: String?): String? =
        runCatching { URI(url ?: return null).path }.getOrNull()

    private val GOOGLE_VIDEO_SEARCH_QUERY = Regex("(?:^|&)(?:tbm=vid|udm=7)(?:&|$)")

    private fun looksLikeHost(input: String): Boolean {
        if (input.any { it.isWhitespace() }) return false
        val hostPart = input.substringBefore('/').substringBefore('?').substringBefore('#')
        if (!hostPart.contains('.')) return false
        return runCatching { URI("https://$input").host != null }.getOrDefault(false)
    }
}
