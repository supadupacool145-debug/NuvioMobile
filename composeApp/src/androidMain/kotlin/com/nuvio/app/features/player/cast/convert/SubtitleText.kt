package com.nuvio.app.features.player.cast.convert

import java.util.Locale

/** A subtitle track inside the film, in file order. */
class EmbeddedSubtitle(
    /** Unique among the tracks of a film; players report it back as the track's name. */
    val name: String,
    val language: String?,
    val isForced: Boolean,
    val isDefault: Boolean,
)

internal object SubtitleText {
    private val TextCodecs = setOf("S_TEXT/UTF8", "S_TEXT/ASCII", "S_TEXT/ASS", "S_TEXT/SSA", "S_ASS", "S_SSA", "S_TEXT/WEBVTT")
    private val Override = Regex("""\{[^}]*\}""")
    private val Drawing = Regex("""\{[^}]*\\p[1-9][^}]*\}""")
    private val Tag = Regex("""<(/?)([a-zA-Z]*)[^<>]*>""")

    /** Picture subtitles, as on Blu-ray, cannot be turned into text. */
    fun supports(track: MatroskaTrack): Boolean = track.type == 17 && track.codecId in TextCodecs

    fun fromBlock(track: MatroskaTrack, data: ByteArray): String {
        val text = String(data, Charsets.UTF_8).trimEnd('\u0000')
        if (!track.codecId.endsWith("ASS") && !track.codecId.endsWith("SSA")) return clean(text)
        // ReadOrder, Layer, Style, Name, three margins, Effect, Text
        val body = text.split(',', limit = 9).getOrNull(8).orEmpty()
        if (Drawing.containsMatchIn(body)) return ""
        return clean(body.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "))
    }

    /** Plain cue text that keeps only the italics, bold and underlining WebVTT knows. */
    fun clean(text: String): String {
        val out = StringBuilder()
        var last = 0
        val plain = text.replace("\r", "").replace(Override, "")
        Tag.findAll(plain).forEach { match ->
            out.append(escape(plain.substring(last, match.range.first)))
            val name = match.groupValues[2].lowercase()
            if (name in setOf("i", "b", "u")) out.append("<${match.groupValues[1]}$name>")
            last = match.range.last + 1
        }
        out.append(escape(plain.substring(last)))
        return out.lines().map(String::trim).filter(String::isNotEmpty).joinToString("\n")
    }

    fun time(us: Long): String {
        val ms = us.coerceAtLeast(0) / 1_000
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
    }

    private fun escape(text: String) =
        text.replace("&amp;", "&").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
