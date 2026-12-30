package com.nuvio.app.features.player.cast

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CastNextEpisodeTest {
    private fun stream(text: String, group: String? = null) = StreamItem(
        name = "Torrentio",
        description = text,
        addonName = "Torrentio",
        addonId = "t",
        behaviorHints = StreamBehaviorHints(bingeGroup = group),
    )

    @Test
    fun buttonComesWithTheCredits() {
        val hour = 60 * 60_000L
        assertFalse(isAtCastCredits(hour - 125_000, hour))
        assertTrue(isAtCastCredits(hour - 119_000, hour))
        // The list of streams is fetched a little before.
        assertTrue(isAtCastCredits(hour - 145_000, hour, leadMs = 30_000))
        val short = 22 * 60_000L
        assertFalse(isAtCastCredits(short - 90_000, short))
        assertTrue(isAtCastCredits(short - 60_000, short))
        assertFalse(isAtCastCredits(0, 0))
        assertFalse(isAtCastCredits(50_000, 60_000))
    }

    @Test
    fun aSimilarReleaseWinsAmongEquals() {
        val other = stream("Show.S01E06.1080p.WEB-DL.H264-A 👤 40 💾 2 GB")
        val same = stream("Show.S01E06.1080p.WEB-DL.H264-B 👤 40 💾 2 GB", "watched")
        assertEquals(listOf(same, other), listOf(other, same).bestForCast("watched"))
    }

    @Test
    fun butNotWhenItHardlyDownloadsOrCannotPlay() {
        val good = stream("Show.S01E06.1080p.WEB-DL.H264.Eng.Subs-A 👤 80 💾 2 GB")
        val dead = stream("Show.S01E06.1080p.WEB-DL.H264-B 👤 1 💾 2 GB", "watched")
        val unplayable = stream("Show.S01E06.1080p.AV1-C 👤 500 💾 1 GB", "watched")
        assertEquals(listOf(good, dead), listOf(unplayable, dead, good).bestForCast("watched"))
        assertEquals(emptyList(), listOf(unplayable).bestForCast(null))
    }
}
