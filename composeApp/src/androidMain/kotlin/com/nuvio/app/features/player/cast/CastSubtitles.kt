package com.nuvio.app.features.player.cast

import com.nuvio.app.features.player.cast.convert.SubtitleText
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

private val SrtTiming = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
private val AssOverride = Regex("""\{[^}]*\}""")

/** Cast receivers only read WebVTT, while addons mostly serve SRT and sometimes ASS. */
internal fun subtitlesToWebVtt(bytes: ByteArray): String {
    val text = decodeSubtitle(bytes).replace("\r\n", "\n").replace('\r', '\n')
    return when {
        text.trimStart().startsWith("WEBVTT") -> text.trimStart()
        text.contains("[Events]") -> assToWebVtt(text)
        else -> "WEBVTT\n\n" + text.lines().joinToString("\n") { line ->
            val g = SrtTiming.find(line)?.groupValues
            if (g == null) SubtitleText.clean(line) else "${vttTime(g[1], g[2], g[3], g[4])} --> ${vttTime(g[5], g[6], g[7], g[8])}"
        }.trim() + "\n"
    }
}

private fun vttTime(h: String, m: String, s: String, ms: String): String =
    "${h.padStart(2, '0')}:$m:$s.${ms.padEnd(3, '0')}"

private fun assToWebVtt(text: String): String {
    val out = StringBuilder("WEBVTT\n\n")
    var fields = listOf("Layer", "Start", "End", "Style", "Name", "MarginL", "MarginR", "MarginV", "Effect", "Text")
    var inEvents = false
    data class Cue(val start: String, val end: String, val text: String)
    val cues = mutableListOf<Cue>()
    text.lineSequence().forEach { line ->
        when {
            line.startsWith("[") -> inEvents = line.trim() == "[Events]"
            inEvents && line.startsWith("Format:") ->
                fields = line.removePrefix("Format:").split(',').map(String::trim)
            inEvents && line.startsWith("Dialogue:") -> {
                val values = line.removePrefix("Dialogue:").trim().split(",", limit = fields.size)
                val start = values.getOrNull(fields.indexOf("Start"))?.let(::assTime) ?: return@forEach
                val end = values.getOrNull(fields.indexOf("End"))?.let(::assTime) ?: return@forEach
                val body = values.getOrNull(fields.indexOf("Text")).orEmpty()
                    .replace(AssOverride, "")
                    .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
                    .lines().filter(String::isNotBlank).joinToString("\n")
                if (body.isNotBlank()) cues += Cue(start, end, body)
            }
        }
    }
    cues.sortedBy(Cue::start).forEach { out.append(it.start).append(" --> ").append(it.end).append('\n').append(it.text).append("\n\n") }
    return out.toString()
}

private fun assTime(value: String): String? {
    val parts = value.trim().split(':', '.')
    if (parts.size != 4) return null
    return vttTime(parts[0], parts[1], parts[2], parts[3])
}

private fun decodeSubtitle(bytes: ByteArray): String {
    fun at(index: Int) = bytes.getOrNull(index)?.toInt()?.and(0xFF)
    if (at(0) == 0xFF && at(1) == 0xFE) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    if (at(0) == 0xFE && at(1) == 0xFF) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    val start = if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) 3 else 0
    return runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
    }.getOrElse { String(bytes, start, bytes.size - start, Charset.forName("windows-1252")) }
}
