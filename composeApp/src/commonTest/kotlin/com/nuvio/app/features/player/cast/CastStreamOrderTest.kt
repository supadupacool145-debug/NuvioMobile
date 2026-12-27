package com.nuvio.app.features.player.cast

import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
    fun keepsEverythingWhenNothingFits() {
        val all = listOf(stream("Film.AV1"), stream("Film.XviD"))
        assertEquals(all, all.orderedForCast())
    }
}
