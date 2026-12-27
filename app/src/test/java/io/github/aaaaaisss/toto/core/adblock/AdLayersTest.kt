package io.github.aaaaaisss.toto.core.adblock

import org.junit.Assert.assertEquals
import org.junit.Test

class AdLayersTest {

    @Test
    fun `toggle off disables every layer`() {
        assertEquals(AdLayers.ALL_OFF, effectiveLayers(false, AdLayers()))
    }

    @Test
    fun `toggle on keeps configured layers`() {
        val configured = AdLayers(networkBlock = true, skipAssist = false)
        assertEquals(configured, effectiveLayers(true, configured))
    }
}
