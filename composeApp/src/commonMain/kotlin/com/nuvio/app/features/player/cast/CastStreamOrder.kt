package com.nuvio.app.features.player.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState

private fun word(pattern: String) = Regex("""(?<![a-z0-9])(?:$pattern)(?![a-z0-9])""")

private val H264 = word("""h[ .]?264|x264|avc""")
private val Hevc = word("""h[ .]?265|x265|hevc""")
private val TenBit = word("""10[ -]?bit|hi10p?""")
private val NeverPlays = word("""av1|xvid|divx|vc-?1|mpeg-?2|vvc|h[ .]?266|avi|wmv|iso|3d|sbs""")
private val DolbyVision = word("""dv|dovi|dolby[ .]?vision""")
private val Hdr = word("""hdr|hdr10|hdr10p|hlg""")
private val Remux = word("""remux""")
private val Seeders = Regex("""(?:👤|seeders?:?)\s*(\d+)""")
private val SizeGb = Regex("""(\d+(?:[.,]\d+)?)\s*gi?b(?![a-z])""")

/**
 * How likely a Cast device plays [stream] well, judged by its release name; null when it will not.
 * H.264 in 1080p comes first. HEVC and 4K depend on the TV, so they follow.
 */
internal fun castSuitability(stream: StreamItem): Int? {
    val text = listOfNotNull(stream.name, stream.title, stream.description, stream.behaviorHints.filename)
        .joinToString(" ").lowercase()
    val h264 = H264.containsMatchIn(text)
    val hevc = Hevc.containsMatchIn(text)
    if (!h264 && NeverPlays.containsMatchIn(text)) return null
    if (h264 && TenBit.containsMatchIn(text)) return null
    // Dolby Vision without an HDR10 layer shows wrong colours on other TVs.
    if (DolbyVision.containsMatchIn(text) && !Hdr.containsMatchIn(text)) return null

    var score = when {
        h264 -> 60
        hevc -> 10
        else -> 35
    }
    score += when {
        "2160p" in text || word("4k|uhd").containsMatchIn(text) -> if (h264) -10 else -20
        "1080p" in text -> 20
        "720p" in text -> 12
        else -> 0
    }
    if (word("mp4").containsMatchIn(text)) score += 6
    if (Remux.containsMatchIn(text)) score -= 25
    val size = SizeGb.findAll(text).mapNotNull { it.groupValues[1].replace(',', '.').toDoubleOrNull() }.maxOrNull()
    if (size != null && size > 15) score -= 15
    Seeders.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { seeders ->
        score += when {
            seeders < 3 -> -40
            seeders < 10 -> -15
            seeders < 30 -> 0
            seeders < 100 -> 6
            else -> 10
        }
    }
    return score
}

/** Best streams for the TV first, unplayable ones left out unless nothing else is there. */
internal fun List<StreamItem>.orderedForCast(): List<StreamItem> {
    val scored = map { it to castSuitability(it) }
    val playable = scored.filter { it.second != null }
    if (playable.isEmpty()) return this
    return playable.sortedByDescending { it.second }.map { it.first }
}

@Composable
internal fun StreamsUiState.orderedForConnectedTv(): StreamsUiState {
    val connection by PlatformCast.connection.collectAsStateWithLifecycle()
    if (!connection.connected) return this
    return remember(this) {
        copy(groups = groups.map { group -> group.copy(streams = group.streams.orderedForCast()) })
    }
}
