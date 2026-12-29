package com.nuvio.app.features.player.cast

import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastStreamOrderTest {
    private fun stream(text: String) = StreamItem(name = "Torrentio", description = text, addonName = "Torrentio", addonId = "t")

    @Test
    fun h264In1080pComesFirst() {
        val names = listOf(
            "Film.2024.2160p.WEB-DL.DV.HDR.H265-A 👤 900 💾 22 GB",
            "Film.2024.1080p.BluRay.x265.10bit-B 👤 300 💾 4 GB",
            "Film.2024.1080p.WEB-DL.H264.AAC-C 👤 32 💾 6.59 GB",
            "Film.2024.1080p.WEB-DL.DDP5.1.H.264-D 👤 0 💾 7 GB",
            "Film.2024.720p.x264-E 👤 200 💾 1.2 GB",
        )
        val ordered = names.map(::stream).orderedForCast().map { it.description }
        assertEquals(names[2], ordered.first())
        assertEquals(names[4], ordered[1])
        assertEquals(names[0], ordered.last())
        assertEquals(names.size, ordered.size)
    }

    @Test
    fun leavesOutWhatNeverPlays() {
        assertNull(castSuitability(stream("Film.1080p.AV1.Opus")))
        assertNull(castSuitability(stream("Film.2160p.DV.HEVC")))
        assertNull(castSuitability(stream("Anime.1080p.Hi10P.x264")))
        assertNull(castSuitability(stream("Old.Film.XviD.avi")))
        assertNotNull(castSuitability(stream("Film.2160p.DV.HDR10.HEVC")))
        // Letters inside other words mean nothing.
        assertNotNull(castSuitability(stream("Dvina.2020.1080p.WEB")))
    }

    @Test
    fun subtitlesGoFirst() {
        val names = listOf(
            "Show.S01E02.1080p.WEBRip.x264-A 👤 500 💾 1 GB",
            "Show.S01E02.1080p.WEB-DL.H264.ESub-B 👤 40 💾 1 GB",
            "Show.S01E02.1080p.WEB.x265.Multi-Subs-C 👤 90 💾 1 GB",
            "Show.S01E02.1080p.WEB.AV1.MSubs-D 👤 90 💾 1 GB",
        )
        assertEquals(listOf(names[1], names[2], names[0]), names.map(::stream).orderedForCast().map { it.description })
        listOf("Film.1080p.[Subbed]", "Film English Subs 1080p", "Film.1080p.MultiSub", "Film + Subtitles", "Film.EngSub.720p", "Film.Eng.Subs.Ita.Subs")
            .forEach { assertTrue(mentionsSubtitles(stream(it)), it) }
        listOf("Suburbia.1080p", "The.Substance.2024.1080p", "Film.NoSubs.1080p", "Submarine.2010", "Film.KORSUB.1080p", "Film.1080p.ITA.SUBS", "Film.VOSTFR.1080p")
            .forEach { assertFalse(mentionsSubtitles(stream(it)), it) }
    }

    @Test
    fun keepsEverythingWhenNothingFits() {
        val all = listOf(stream("Film.AV1"), stream("Film.XviD"))
        assertEquals(all, all.orderedForCast())
    }
}
