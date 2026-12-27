package io.github.aaaaaisss.toto.core.video

import io.github.aaaaaisss.toto.core.video.PipStateMachine.Effect
import io.github.aaaaaisss.toto.core.video.PipStateMachine.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipStateMachineTest {

    private fun pipPlaying(): PipStateMachine {
        val sm = PipStateMachine()
        sm.onPrimaryVideoChanged("reel-1", playing = true)
        sm.onEnterPipRequested()
        return sm
    }

    @Test
    fun `non-target reel pause is never auto-resumed`() {
        // ねこぶらうざのショートPiPループの再発防止:
        // YouTubeが正当に止めた非アクティブリールを蘇生させない。
        val sm = pipPlaying()
        assertTrue(sm.onVideoPaused("reel-2", userInitiated = false).isEmpty())
        assertTrue(sm.onVideoPaused("reel-3", userInitiated = false).isEmpty())
    }

    @Test
    fun `target pause in pip with play intent auto-resumes`() {
        val sm = pipPlaying()
        assertEquals(
            listOf(Effect.PlayVideo("reel-1")),
            sm.onVideoPaused("reel-1", userInitiated = false)
        )
    }

    @Test
    fun `user pause is respected afterwards`() {
        val sm = pipPlaying()
        sm.onVideoPaused("reel-1", userInitiated = true)
        assertTrue(sm.onVideoPaused("reel-1", userInitiated = false).isEmpty())
    }

    @Test
    fun `inline pause is not auto-resumed`() {
        val sm = PipStateMachine()
        sm.onPrimaryVideoChanged("v1", playing = true)
        assertTrue(sm.onVideoPaused("v1", userInitiated = false).isEmpty())
    }

    @Test
    fun `explicit user intent emits effect for target only`() {
        val sm = pipPlaying()
        assertEquals(listOf(Effect.PauseVideo("reel-1")), sm.onUserIntent(Intent.PAUSE))
        assertEquals(listOf(Effect.PlayVideo("reel-1")), sm.onUserIntent(Intent.PLAY))
    }

    @Test
    fun `pip enter requires target and is idempotent`() {
        val sm = PipStateMachine()
        assertTrue(sm.onEnterPipRequested().isEmpty())
        sm.onPrimaryVideoChanged("v1", playing = true)
        assertEquals(listOf(Effect.EnterPip), sm.onEnterPipRequested())
        assertTrue(sm.onEnterPipRequested().isEmpty())
        assertEquals(listOf(Effect.ExitPip), sm.onPipExited())
    }
}
