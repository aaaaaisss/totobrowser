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
    fun `non http scheme is not upgraded`() {
        assertNull(UrlPolicy.upgradeToHttps("ftp://example.com/"))
    }
}
