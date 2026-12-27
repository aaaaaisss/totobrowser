package io.github.aaaaaisss.toto.data

import io.github.aaaaaisss.toto.core.model.Settings
import io.github.aaaaaisss.toto.core.model.Tab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StateCodecTest {

    @Test
    fun `round trip preserves tabs settings and japanese titles`() {
        val state = PersistedState(
            tabs = listOf(
                Tab("a", "https://example.com/?q=とと&x=1", "ととぶらうざ\t改行\n入り"),
                Tab("b", "about:blank", ""),
            ),
            selectedId = "b",
            settings = Settings(adBlockingEnabled = false, darkMode = true, playbackRate = 1.5f),
        )
        val result = StateCodec.decode(StateCodec.encode(state))
        assertTrue(result is StateCodec.DecodeResult.Ok)
        assertEquals(state, (result as StateCodec.DecodeResult.Ok).state)
    }

    @Test
    fun `corrupt payload is reported with raw text intact`() {
        val raw = "toto-state v=1\ntab broken-line"
        val result = StateCodec.decode(raw)
        assertTrue(result is StateCodec.DecodeResult.Corrupt)
        assertEquals(raw, (result as StateCodec.DecodeResult.Corrupt).raw)
    }

    @Test
    fun `unsupported schema version is corrupt not silently empty`() {
        val result = StateCodec.decode("toto-state v=99\nselected=a")
        assertTrue(result is StateCodec.DecodeResult.Corrupt)
    }

    @Test
    fun `blank payload is corrupt`() {
        assertTrue(StateCodec.decode("") is StateCodec.DecodeResult.Corrupt)
    }
}
