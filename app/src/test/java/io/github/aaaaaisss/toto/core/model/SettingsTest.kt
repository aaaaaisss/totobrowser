package io.github.aaaaaisss.toto.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsTest {

    @Test
    fun `normalized clamps playback rate and restores blank search template`() {
        val s = Settings(playbackRate = 99f, searchTemplate = " ").normalized()
        assertEquals(Settings.MAX_PLAYBACK_RATE, s.playbackRate)
        assertEquals(Settings.DEFAULT_SEARCH_TEMPLATE, s.searchTemplate)
    }

    @Test
    fun `playback rate cycles through steps`() {
        assertEquals(1.25f, Settings.nextPlaybackRate(1.0f))
        assertEquals(1.0f, Settings.nextPlaybackRate(0.75f))
        // 候補外の値からは先頭に戻る
        assertEquals(1.0f, Settings.nextPlaybackRate(3.3f))
    }
}
