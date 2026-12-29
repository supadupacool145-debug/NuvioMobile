package com.nuvio.app.features.player.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CastPlayIntentTest {
    @Test
    fun aPausedFilmIsNotCalledBack() {
        val next = afterDrop(wantsPlaying = false, playerOpen = true) { error("must not even be counted") }
        assertEquals(AfterDrop.WaitForPlay, next)
        assertEquals(AfterDrop.Leave, afterDrop(wantsPlaying = false, playerOpen = false) { true })
    }

    @Test
    fun aRunningFilmIsCalledBackAndKeptWhenThatFails() {
        assertEquals(AfterDrop.Reconnect, afterDrop(wantsPlaying = true, playerOpen = true) { true })
        assertEquals(AfterDrop.WaitForPlay, afterDrop(wantsPlaying = true, playerOpen = true) { false })
    }

    @Test
    fun thePauseForAJumpIsNotThePersons() {
        val intent = CastPlayIntent()
        intent.onTvState(isPlaying = false, isPaused = true, busy = true)
        assertTrue(intent.wantsPlaying)
        intent.set(false)
        intent.onTvState(isPlaying = true, isPaused = false, busy = true)
        assertFalse(intent.wantsPlaying)
    }

    @Test
    fun theTvRemoteCounts() {
        val intent = CastPlayIntent()
        intent.onTvState(isPlaying = false, isPaused = true, busy = false)
        assertFalse(intent.wantsPlaying)
        // Buffering says nothing.
        intent.onTvState(isPlaying = false, isPaused = false, busy = false)
        assertFalse(intent.wantsPlaying)
        intent.onTvState(isPlaying = true, isPaused = false, busy = false)
        assertTrue(intent.wantsPlaying)
    }
}
