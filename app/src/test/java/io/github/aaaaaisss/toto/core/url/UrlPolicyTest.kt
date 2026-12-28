package io.github.aaaaaisss.toto.core.url

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlPolicyTest {

    @Test
    fun `host-like input becomes https url`() {
        assertEquals("https://example.com/path", UrlPolicy.resolveInput("example.com/path"))
    }

    @Test
    fun `http is upgraded to https`() {
        assertEquals("https://example.com/", UrlPolicy.resolveInput("http://example.com/"))
    }

    @Test
    fun `plain words become search`() {
        assertTrue(UrlPolicy.resolveInput("とと ぶらうざ").startsWith("https://www.google.com/search?q="))
    }

    @Test
    fun `empty input is about blank`() {
        assertEquals("about:blank", UrlPolicy.resolveInput("  "))
    }

    @Test
    fun `host matching includes subdomains only`() {
        assertTrue(UrlPolicy.hostMatches("m.youtube.com", "youtube.com"))
        assertTrue(UrlPolicy.hostMatches("youtube.com", "youtube.com"))
        assertFalse(UrlPolicy.hostMatches("notyoutube.com", "youtube.com"))
        assertFalse(UrlPolicy.hostMatches(null, "youtube.com"))
    }

    @Test
    fun `youtube host variants`() {
        assertTrue(UrlPolicy.isYoutubeUrl("https://m.youtube.com/watch?v=x"))
        assertFalse(UrlPolicy.isYoutubeUrl("https://notyoutube.com/"))
        assertFalse(UrlPolicy.isYoutubeUrl("https://youtube-nocookie.com/embed/x"))
        assertTrue(UrlPolicy.isYoutubeUrl("https://youtube-nocookie.com/embed/x", includeNoCookie = true))
        assertFalse(UrlPolicy.isYoutubeUrl("https://youtu.be/x"))
        assertTrue(UrlPolicy.isYoutubeUrl("https://youtu.be/x", includeShortLink = true))
    }

    @Test
    fun `configured host matching`() {
        val configured = listOf("https://www.example.com/path", "video.example.org")
        assertTrue(UrlPolicy.hostMatchesAnyConfigured("www.example.com", configured))
        assertTrue(UrlPolicy.hostMatchesAnyConfigured("cdn.video.example.org", configured))
        assertFalse(UrlPolicy.hostMatchesAnyConfigured("notexample.com", configured))
        assertFalse(UrlPolicy.hostMatchesAnyConfigured(null, configured))
    }

    @Test
    fun `non http scheme is not upgraded`() {
        assertNull(UrlPolicy.upgradeToHttps("ftp://example.com/"))
    }

    @Test
    fun `upgrade preserves encoded path and underscore host`() {
        // URI再構築方式だと %2F が / に化け、アンダースコアhostが落ちる。
        assertEquals(
            "https://example.com/a%2Fb?x=%20",
            UrlPolicy.upgradeToHttps("http://example.com/a%2Fb?x=%20")
        )
        assertEquals(
            "https://my_host.example/",
            UrlPolicy.upgradeToHttps("http://my_host.example/")
        )
        assertEquals("https://example.com/", UrlPolicy.upgradeToHttps("https://example.com/"))
        assertNull(UrlPolicy.upgradeToHttps("https://exa mple.com/"))
    }

    @Test
    fun `https prefix check does not require parseable host`() {
        assertTrue(UrlPolicy.isHttpsUrl("HTTPS://example.com/"))
        // IDN・アンダースコアhostはURI.hostがnullでも遷移自体は塞がない。
        assertTrue(UrlPolicy.isHttpsUrl("https://my_host.example/"))
        assertFalse(UrlPolicy.isHttpsUrl("http://example.com/"))
        assertFalse(UrlPolicy.isHttpsUrl(null))
        assertTrue(UrlPolicy.isHttpOrHttpsUrl("http://example.com/"))
        assertTrue(UrlPolicy.isHttpOrHttpsUrl("https://example.com/"))
        assertFalse(UrlPolicy.isHttpOrHttpsUrl("intent://example.com/#Intent;end"))
        assertFalse(UrlPolicy.isHttpOrHttpsUrl(null))
    }

    @Test
    fun `youtube host check without url parsing`() {
        assertTrue(UrlPolicy.isYoutubeHost("m.youtube.com"))
        assertFalse(UrlPolicy.isYoutubeHost("notyoutube.com"))
        assertFalse(UrlPolicy.isYoutubeHost("youtu.be"))
        assertTrue(UrlPolicy.isYoutubeHost("youtu.be", includeShortLink = true))
        assertFalse(UrlPolicy.isYoutubeHost(null, includeShortLink = true))
    }

    @Test
    fun `youtube shorts document`() {
        assertTrue(UrlPolicy.isYoutubeShortsUrl("https://www.youtube.com/shorts/abc"))
        assertTrue(UrlPolicy.isYoutubeShortsUrl("https://m.youtube.com/shorts/abc?x=1"))
        assertFalse(UrlPolicy.isYoutubeShortsUrl("https://www.youtube.com/watch?v=abc"))
        assertFalse(UrlPolicy.isYoutubeShortsUrl("https://example.com/shorts/abc"))
        assertFalse(UrlPolicy.isYoutubeShortsUrl(null))
    }

    @Test
    fun `google translate document`() {
        assertTrue(UrlPolicy.isGoogleTranslateUrl("https://translate.google.com/translate?sl=auto&u=x"))
        assertFalse(UrlPolicy.isGoogleTranslateUrl("https://translate.google.com/"))
        assertFalse(UrlPolicy.isGoogleTranslateUrl("https://example.com/translate"))
        assertFalse(UrlPolicy.isGoogleTranslateUrl(null))
    }

    @Test
    fun `google search and video search documents`() {
        assertTrue(UrlPolicy.isGoogleSearchUrl("https://www.google.com/search?q=x"))
        assertFalse(UrlPolicy.isGoogleSearchUrl("https://www.google.com/maps"))
        assertFalse(UrlPolicy.isGoogleSearchUrl("https://notgoogle.com/search?q=x"))
        assertTrue(UrlPolicy.isGoogleVideoSearchUrl("https://www.google.com/search?q=x&tbm=vid"))
        assertTrue(UrlPolicy.isGoogleVideoSearchUrl("https://www.google.com/search?udm=7&q=x"))
        assertFalse(UrlPolicy.isGoogleVideoSearchUrl("https://www.google.com/search?q=tbm%3Dvid"))
        assertFalse(UrlPolicy.isGoogleVideoSearchUrl("https://www.google.com/search?q=x"))
    }

    @Test
    fun `video playback document`() {
        assertTrue(UrlPolicy.isVideoPlaybackUrl("https://www.youtube.com/watch?v=x"))
        assertTrue(UrlPolicy.isVideoPlaybackUrl("https://www.youtube-nocookie.com/embed/x"))
        assertTrue(UrlPolicy.isVideoPlaybackUrl("https://www.google.com/search?q=x&udm=7"))
        assertFalse(UrlPolicy.isVideoPlaybackUrl("https://www.google.com/search?q=x"))
        assertFalse(UrlPolicy.isVideoPlaybackUrl("https://example.com/"))
    }

    @Test
    fun `youtube service worker url is host and path based`() {
        assertTrue(UrlPolicy.isYoutubeServiceWorkerUrl("https://www.youtube.com/sw.js"))
        assertTrue(UrlPolicy.isYoutubeServiceWorkerUrl("https://m.youtube.com/service_worker/abc"))
        assertTrue(UrlPolicy.isYoutubeServiceWorkerUrl("https://rr1.googlevideo.com/videoplayback.js?x=1"))
        // 部分文字列一致時代に巻き添えだった無関係ホスト・クエリ中文字列は対象外。
        assertFalse(UrlPolicy.isYoutubeServiceWorkerUrl("https://notyoutube.com/sw.js"))
        assertFalse(UrlPolicy.isYoutubeServiceWorkerUrl("https://example.com/?u=youtube.com/sw.js"))
        assertFalse(UrlPolicy.isYoutubeServiceWorkerUrl("https://www.youtube.com/watch?v=x"))
        assertFalse(UrlPolicy.isYoutubeServiceWorkerUrl("https://rr1.googlevideo.com/videoplayback?x=.js"))
        assertFalse(UrlPolicy.isYoutubeServiceWorkerUrl(null))
    }

    @Test
    fun `ad network url is host and path based`() {
        assertTrue(UrlPolicy.isAdNetworkUrl("https://googleads.g.doubleclick.net/pagead/id"))
        assertTrue(UrlPolicy.isAdNetworkUrl("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js"))
        assertTrue(UrlPolicy.isAdNetworkUrl("https://www.googleadservices.com/pagead/conversion/"))
        assertTrue(UrlPolicy.isAdNetworkUrl("https://www.youtube.com/pagead/interaction/"))
        assertTrue(UrlPolicy.isAdNetworkUrl("https://www.google.com/pagead/aclk?x=1"))
        // 動画本体・player API・通常ページは止めない。
        assertFalse(UrlPolicy.isAdNetworkUrl("https://rr1.googlevideo.com/videoplayback?x=1"))
        assertFalse(UrlPolicy.isAdNetworkUrl("https://www.youtube.com/youtubei/v1/player?prettyPrint=false"))
        assertFalse(UrlPolicy.isAdNetworkUrl("https://www.youtube.com/watch?v=x"))
        assertFalse(UrlPolicy.isAdNetworkUrl("https://notdoubleclick.net/pagead/"))
        assertFalse(UrlPolicy.isAdNetworkUrl("https://example.com/pagead/banner"))
        assertFalse(UrlPolicy.isAdNetworkUrl("https://example.com/?u=doubleclick.net"))
        assertFalse(UrlPolicy.isAdNetworkUrl(null))
        // 計測・タグ配信は止めない（リトライ待ち・ロボット確認の副作用回避）。
        assertFalse(UrlPolicy.isAdNetworkUrl("https://www.google-analytics.com/g/collect?v=2"))
        assertFalse(UrlPolicy.isAdNetworkUrl("https://www.googletagservices.com/tag/js/gpt.js"))
        // 測定用の分類名。
        assertEquals("doubleclick.net", UrlPolicy.adNetworkCategory("https://googleads.g.doubleclick.net/pagead/id"))
        assertEquals("pagead", UrlPolicy.adNetworkCategory("https://www.youtube.com/pagead/interaction/"))
        assertEquals("activeview", UrlPolicy.adNetworkCategory("https://www.youtube.com/pcs/activeview?x=1"))
        assertEquals(null, UrlPolicy.adNetworkCategory("https://www.youtube.com/watch?v=x"))
    }

    @Test
    fun `chrome like user agent strips webview tokens only`() {
        val webViewUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/120.0.6099.43 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.43 Mobile Safari/537.36",
            UrlPolicy.chromeLikeUserAgent(webViewUa)
        )
        // 通常Chrome UAはそのまま。
        val chromeUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.6099.43 Mobile Safari/537.36"
        assertEquals(chromeUa, UrlPolicy.chromeLikeUserAgent(chromeUa))
    }
}
