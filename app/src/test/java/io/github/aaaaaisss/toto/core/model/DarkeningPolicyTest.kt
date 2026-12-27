package io.github.aaaaaisss.toto.core.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DarkeningPolicyTest {

    @Test
    fun `darkening applies to normal pages only when enabled`() {
        assertTrue(DarkeningPolicy.allowAlgorithmicDarkening(true, "https://example.com/"))
        assertFalse(DarkeningPolicy.allowAlgorithmicDarkening(false, "https://example.com/"))
    }

    @Test
    fun `video pages are excluded even when dark mode is on`() {
        assertFalse(DarkeningPolicy.allowAlgorithmicDarkening(true, "https://m.youtube.com/watch?v=x"))
        assertFalse(DarkeningPolicy.allowAlgorithmicDarkening(true, "https://youtu.be/x"))
        assertTrue(DarkeningPolicy.allowAlgorithmicDarkening(true, "https://notyoutube.com/"))
    }
}
