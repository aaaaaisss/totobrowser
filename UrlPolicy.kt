package io.github.aaaaaisss.toto.core.url

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * アドレスバー入力の解釈。純粋ロジックとして単体テスト対象にする。
 */
object UrlPolicy {

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")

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

    private fun looksLikeHost(input: String): Boolean {
        if (input.any { it.isWhitespace() }) return false
        val hostPart = input.substringBefore('/').substringBefore('?').substringBefore('#')
        if (!hostPart.contains('.')) return false
        return runCatching { URI("https://$input").host != null }.getOrDefault(false)
    }
}
