package io.github.aaaaaisss.toto.core.model

import io.github.aaaaaisss.toto.core.url.UrlPolicy

/**
 * 暗色化の方針。旧ねこぶらうざの知見を再利用する:
 * WebView標準の Algorithmic Darkening は全画面video surfaceにも及び得るため、
 * 動画サイトでは設定ONでも標準暗色化を止める。CSS反転の二重掛けはしない。
 */
object DarkeningPolicy {

    private val VIDEO_HOSTS = listOf("youtube.com", "youtu.be", "youtube-nocookie.com")

    fun isVideoPage(url: String?): Boolean {
        val host = UrlPolicy.hostOf(url) ?: return false
        return VIDEO_HOSTS.any { UrlPolicy.hostMatches(host, it) }
    }

    fun allowAlgorithmicDarkening(darkMode: Boolean, url: String?): Boolean =
        darkMode && !isVideoPage(url)
}
