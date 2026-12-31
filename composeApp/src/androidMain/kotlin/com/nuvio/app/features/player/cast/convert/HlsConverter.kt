package com.nuvio.app.features.player.cast.convert

import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Turns one audio codec into AAC. Called from one thread at a time. */
interface AudioTranscoder : Closeable {
    val config: AacConfig
    fun convert(data: ByteArray, timeUs: Long): List<AacFrame>
    /** What is still inside the codecs at the end of the film. */
    fun finish(): List<AacFrame>
}

class AudioTrackInfo(
    val matroskaCodec: String,
    val codecPrivate: ByteArray,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int = 0,
)

/**
 * Presents a Matroska file as an HLS stream. The picture is only repackaged; sound that Cast devices
 * do not play is converted to stereo AAC. Segments are made when they are asked for, and one ahead.
 */
class HlsConverter private constructor(
    private val source: ByteSource,
    private val reader: SeekableReader,
    private val cacheDir: File,
    preferredLanguages: List<String>,
    private val transcoderFor: (AudioTrackInfo) -> AudioTranscoder?,
) : Closeable {
    private class Part(val startUs: Long, val endUs: Long, val position: Long)

    private val file = MatroskaFile.parse(reader)
    private val videoTrack = file.tracks.firstOrNull(VideoConfig::supports)
        ?: throw UnsupportedMediaException("No H.264 or HEVC video")
    private val video = VideoConfig(videoTrack)
    private val audioTrack: MatroskaTrack?
    private val copiedAudio: AacConfig?
    private val audio: AacConfig?
    private var transcoder: AudioTranscoder? = null

    private val textTracks = file.tracks.filter(SubtitleText::supports).take(MAX_SUBTITLES)
    /** Per part, the finished cues of each text track. Small enough to keep for the whole film. */
    private val texts = ConcurrentHashMap<Int, List<String>>()
    private val external = arrayOfNulls<String>(EXTERNAL_SLOTS)
    private var externalCount = 0

    val subtitles: List<EmbeddedSubtitle> = nameSubtitles()

    private val parts = planParts()
    private val frameDuration = videoTrack.defaultDurationUs.takeIf { it > 0 }?.let { it * 9 / 100 } ?: 3_750L
    private val writers: Map<String, SegmentWriter>

    // Conversion state, guarded by [lock].
    private val lock = Any()
    private var frames: Iterator<MediaFrame>? = null
    private var pendingKey: MediaFrame? = null
    private var nextIndex = -1
    private var nextAudioPosition = -1L
    private val ahead = Executors.newSingleThreadExecutor { task -> Thread(task, "cast-convert").apply { isDaemon = true } }
    @Volatile private var closed = false
    @Volatile private var brokenTries = 0
    private val isFilling = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var lastRequested = 0
    @Volatile private var lastFormat = ""
    @Volatile private var producing = -1
    /** Where a jump in progress goes, or -1. */
    @Volatile private var jumpTarget = -1
    /** Parts of the film that cannot be read, however often they are asked for. */
    private val damaged = ConcurrentHashMap.newKeySet<Int>()

    val isHevc: Boolean get() = video.isHevc
    val durationMs: Long get() = parts.last().endUs / 1_000
    val description: String

    init {
        var chosen: MatroskaTrack? = null
        var copied: AacConfig? = null
        // A film with sound in another language beats a silent one.
        for (track in audioByPreference(preferredLanguages)) {
            copied = copyableAac(track)
            if (copied == null) transcoder = newTranscoder(track)
            if (copied != null || transcoder != null) {
                chosen = track
                break
            }
        }
        audioTrack = chosen
        copiedAudio = copied
        audio = copied ?: transcoder?.config
        writers = buildMap {
            if (!video.isHevc && audio?.fitsAdts != false) put("ts", TsSegmentWriter(video, audio))
            put("m4s", Mp4SegmentWriter(video, audio, frameDuration))
        }
        description = "${video.codecs} ${video.width}x${video.height}, audio ${(audioTrack ?: file.tracks.firstOrNull(MatroskaTrack::isAudio))?.codecId ?: "none"} " +
            when {
                copiedAudio != null -> "copied"
                audio != null -> "converted"
                else -> "dropped"
            } + ", ${parts.size} segments, ${textTracks.size} subtitles of " +
            "${file.tracks.count { it.type == 17 }}"
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
    }

    val canUseTs: Boolean get() = "ts" in writers

    /** The playlist to open; [format] is `ts` or `m4s`. */
    fun masterPlaylist(format: String): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
        val seconds = (parts.last().endUs / 1_000_000).coerceAtLeast(1)
        subtitles.forEachIndexed { index, track ->
            appendSubtitle(track.name, track.language, track.isForced, "text-$index-$format.m3u8")
        }
        // Read only once such a track is chosen, so they can be filled while the film plays.
        repeat(EXTERNAL_SLOTS) { appendSubtitle(externalName(it), null, false, "text-e$it-$format.m3u8") }
        append("#EXT-X-STREAM-INF:BANDWIDTH=${(source.length * 8 / seconds).coerceIn(1_000_000, 200_000_000)}")
        append(",CODECS=\"").append(listOfNotNull(video.codecs, audio?.codecs).joinToString(",")).append('"')
        if (video.width > 0) append(",RESOLUTION=${video.width}x${video.height}")
        append(",SUBTITLES=\"text\"")
        append('\n').append("$format.m3u8\n")
    }

    private fun StringBuilder.appendSubtitle(name: String, language: String?, forced: Boolean, uri: String) {
        append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"text\",NAME=\"").append(name).append('"')
        if (!language.isNullOrBlank()) append(",LANGUAGE=\"").append(language.replace("\"", "")).append('"')
        append(",DEFAULT=NO,AUTOSELECT=NO,FORCED=").append(if (forced) "YES" else "NO")
        append(",URI=\"").append(uri).append("\"\n")
    }

    /** Makes a whole subtitle file selectable by the returned name; null when all places are taken. */
    fun addExternalSubtitle(webVtt: String): String? = synchronized(external) {
        val known = external.indexOfFirst { it == webVtt }
        if (known >= 0) return externalName(known)
        if (externalCount == EXTERNAL_SLOTS) return null
        external[externalCount] = webVtt
        externalName(externalCount++)
    }

    /** Frees the places of whole files. Only before a new address is given out, as players remember them. */
    fun clearExternalSubtitles() = synchronized(external) {
        external.fill(null)
        externalCount = 0
    }

    /** [track] is an index into [subtitles], or `e` and the place of an external file. */
    fun subtitlePlaylist(track: String, format: String): String = buildString {
        val whole = track.startsWith("e")
        val longest = if (whole) parts.last().endUs else parts.maxOf { it.endUs - it.startUs }
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:${(longest + 999_999) / 1_000_000}\n")
        append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        if (whole) {
            append(String.format(Locale.ROOT, "#EXTINF:%.6f,\n", (parts.last().endUs - parts.first().startUs) / 1_000_000.0))
            append("text-$track-0-$format.vtt\n")
        } else {
            parts.forEachIndexed { index, part ->
                append(String.format(Locale.ROOT, "#EXTINF:%.6f,\n", (part.endUs - part.startUs) / 1_000_000.0))
                append("text-$track-$index-$format.vtt\n")
            }
        }
        append("#EXT-X-ENDLIST\n")
    }

    /** Cues come out of the same pass as the picture, so this waits for that instead of reading twice. */
    fun subtitleSegment(track: String, index: Int, format: String): String {
        val body = if (track.startsWith("e")) {
            synchronized(external) { track.drop(1).toIntOrNull()?.let(external::getOrNull) }.orEmpty()
                .replaceFirst(VTT_HEADER, "")
        } else {
            val number = track.toIntOrNull() ?: throw UnsupportedMediaException("No such subtitles")
            val deadline = System.nanoTime() + SUBTITLE_WAIT_NS
            while (!closed && !texts.containsKey(index) && System.nanoTime() < deadline) Thread.sleep(50)
            texts[index]?.getOrNull(number).orEmpty()
        }
        val offset = if (format == "ts") TsSegmentWriter.START_OFFSET else 0L
        return "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:$offset,LOCAL:00:00:00.000\n\n$body"
    }

    private fun nameSubtitles(): List<EmbeddedSubtitle> {
        val used = HashSet<String>()
        return textTracks.map { track ->
            val language = track.language?.takeIf { it != "und" }
            val spoken = language?.let { Locale.forLanguageTag(it.replace('_', '-')).getDisplayLanguage(Locale.ENGLISH) }
            val base = listOfNotNull(spoken?.takeIf(String::isNotBlank), track.name?.takeIf { !it.equals(spoken, true) })
                .joinToString(" ").replace("\"", "'").replace(Regex("""\s+"""), " ").trim().ifEmpty { "Subtitles" }
            var name = base
            var number = 2
            while (!used.add(name)) name = "$base ${number++}"
            EmbeddedSubtitle(
                name = name,
                language = language,
                isForced = track.isForced || track.name.orEmpty().contains("forced", ignoreCase = true),
                isDefault = track.isDefault,
            )
        }
    }

    fun mediaPlaylist(format: String): String = buildString {
        val longest = parts.maxOf { it.endUs - it.startUs }
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:${(longest + 999_999) / 1_000_000}\n")
        append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n")
        if (format == "m4s") append("#EXT-X-MAP:URI=\"init.mp4\"\n")
        parts.forEachIndexed { index, part ->
            append(String.format(Locale.ROOT, "#EXTINF:%.6f,\n", (part.endUs - part.startUs) / 1_000_000.0))
            append("$index.$format\n")
        }
        append("#EXT-X-ENDLIST\n")
    }

    fun initSegment(): ByteArray = writers.getValue("m4s").header()!!

    /** The segments a player needs to start at [positionMs]: some also read just before it. */
    private fun startingAt(positionMs: Long): IntRange {
        fun at(ms: Long) = parts.indexOfLast { it.startUs <= ms * 1_000 }.coerceAtLeast(0)
        return at(positionMs - 1_000)..minOf(at(positionMs) + 1, parts.lastIndex)
    }

    fun isReady(positionMs: Long, format: String): Boolean = startingAt(positionMs).all { finished(it, format) != null }

    /**
     * Makes what is needed at [positionMs], so that the TV does not wait for it. A later call for
     * another place ends this one with an exception.
     */
    fun prepare(positionMs: Long, format: String) {
        val needed = startingAt(positionMs)
        jumpTarget = needed.first
        try {
            needed.forEach { index ->
                if (jumpTarget != needed.first) throw SupersededException("Another jump")
                make(index, format)
            }
        } finally {
            if (jumpTarget == needed.first) jumpTarget = -1
        }
    }

    /** [positionMs], or the next place that can be read when that one is damaged. */
    fun pastDamage(positionMs: Long): Long {
        if (startingAt(positionMs).none { it in damaged }) return positionMs
        val next = (startingAt(positionMs).last + 1..parts.lastIndex).firstOrNull { it !in damaged && it - 1 !in damaged }
        return next?.let { parts[it].startUs / 1_000 + 1_100 } ?: positionMs
    }

    /** What the TV asks for. During a jump it still asks for the old place, which must not get in the way. */
    fun segment(index: Int, format: String): File {
        fun isLeftBehind() = jumpTarget.let { it >= 0 && index !in it..it + LOOKAHEAD }
        if (isLeftBehind()) {
            val deadline = System.nanoTime() + JUMP_WAIT_NS
            while (isLeftBehind() && !closed && System.nanoTime() < deadline) {
                finished(index, format)?.let { return it }
                Thread.sleep(50)
            }
            return finished(index, format) ?: throw SupersededException("Left behind")
        }
        return make(index, format, ::isLeftBehind)
    }

    private fun make(index: Int, format: String, isUnwanted: () -> Boolean = { false }): File {
        if (index !in parts.indices || format !in writers) throw UnsupportedMediaException("No such segment")
        lastRequested = index
        lastFormat = format
        // A finished segment must not wait for the one being made, which can take long on a slow download.
        val result = finished(index, format) ?: run {
            // After a jump, what is being made is no longer wanted.
            if (producing.let { it >= 0 && index !in it..it + LOOKAHEAD }) reader.abort()
            synchronized(lock) {
                // A jump may have started while this waited for its turn.
                if (isUnwanted()) throw SupersededException("Left behind")
                produce(index, format)
            }
        }
        if (!closed) runCatching { ahead.execute { produceAhead(index, format) } }
        return result
    }

    private fun finished(index: Int, format: String): File? = File(cacheDir, "$index.$format").takeIf(File::isFile)

    private fun produceAhead(index: Int, format: String) {
        // The TV went elsewhere, or did not take this format.
        fun isOutdated() = lastRequested != index || lastFormat != format
        // From the wanted piece itself, as the TV may have stopped asking for one that took too long.
        for (next in index..minOf(index + STORED_AHEAD, parts.lastIndex)) {
            if (closed || isOutdated()) return
            if (next in damaged || finished(next, format) != null) continue
            val began = System.nanoTime()
            // Fewer pieces are enough when they are very large, and more would fill the phone.
            if (next > index + 2 && storedBytes { it > index } > minOf(MAX_AHEAD_BYTES, cacheDir.usableSpace / 3)) return
            val made = runCatching {
                synchronized(lock) {
                    if (closed || isOutdated()) false else produce(next, format).isFile
                }
            }.onSuccess { if (it) brokenTries = 0 }.onFailure { error ->
                if (error is java.io.IOException && error !is SupersededException && error !is UnsupportedMediaException) brokenTries++
            }.getOrDefault(false)
            if (!made && next !in damaged) return
            // With a minute in hand there is no hurry. Full speed would crowd the Wi-Fi that the TV is on.
            if (next > index + UNPACED_AHEAD) {
                val until = began + (parts[next].endUs - parts[next].startUs) * 1_000 / PACE
                try {
                    while (!closed && !isOutdated() && System.nanoTime() < until) Thread.sleep(50)
                } catch (_: InterruptedException) {
                    // The film was closed.
                    return
                }
            }
        }
    }

    /** The download fails again and again, as opposed to being slow. */
    val isDownloadBroken: Boolean get() = brokenTries >= 3

    /** Goes on loading ahead, also when the TV asks for nothing or an earlier try broke off. */
    fun fill(format: String) {
        if (closed || !isFilling.compareAndSet(false, true)) return
        val queued = runCatching {
            ahead.execute {
                try {
                    produceAhead(lastRequested, format)
                } finally {
                    isFilling.set(false)
                }
            }
        }
        if (queued.isFailure) isFilling.set(false)
    }

    /** How much can be played from [positionMs] without another download; [Long.MAX_VALUE] up to the end. */
    fun readyAheadMs(positionMs: Long, format: String): Long {
        val first = startingAt(positionMs).first
        val missing = (first..parts.lastIndex).firstOrNull { it !in damaged && finished(it, format) == null }
            ?: return Long.MAX_VALUE
        return (parts[missing].startUs / 1_000 - positionMs).coerceAtLeast(0L)
    }

    override fun close() {
        closed = true
        ahead.shutdownNow()
        // Unblocks a conversion that is waiting for data.
        reader.close()
        synchronized(lock) {
            transcoder?.close()
            transcoder = null
            cacheDir.deleteRecursively()
        }
    }

    private fun produce(index: Int, format: String): File {
        if (closed) throw UnsupportedMediaException("Closed")
        val target = File(cacheDir, "$index.$format")
        if (target.isFile) return target
        reader.allow()
        producing = index
        try {
            if (nextIndex != index) restartAt(index)
            val segment = readSegment(index)
            val partial = File(cacheDir, "$index.$format.part")
            partial.writeBytes(writers.getValue(format).write(segment))
            if (!partial.renameTo(target)) throw java.io.IOException("Could not store a piece")
        } catch (error: Throwable) {
            nextIndex = -1
            reader.drop()
            if (error is UnsupportedMediaException) damaged += index
            throw error
        } finally {
            producing = -1
        }
        cacheDir.listFiles().orEmpty().filter { file ->
            val number = file.name.substringBefore('.').toIntOrNull() ?: return@filter false
            number < lastRequested - KEPT_BEHIND || number > lastRequested + STORED_AHEAD + 1
        }.forEach(File::delete)
        var stored = storedBytes()
        if (stored > MAX_STORED_BYTES) {
            cacheDir.listFiles().orEmpty()
                .mapNotNull { file -> file.name.substringBefore('.').toIntOrNull()?.let { it to file } }
                .filter { it.first < lastRequested - 1 }
                .sortedBy { it.first }
                .forEach { (_, file) ->
                    if (stored <= MAX_STORED_BYTES) return@forEach
                    stored -= file.length()
                    file.delete()
                }
        }
        return target
    }

    private fun storedBytes(isCounted: (Int) -> Boolean = { true }): Long = cacheDir.listFiles().orEmpty()
        .filter { file -> file.name.substringBefore('.').toIntOrNull()?.let(isCounted) == true }
        .sumOf(File::length)

    private fun restartAt(index: Int) {
        val part = parts[index]
        if (audioTrack != null && copiedAudio == null && audio != null) {
            transcoder?.close()
            transcoder = null
            transcoder = newTranscoder(audioTrack) ?: throw java.io.IOException("No free sound converter")
        }
        nextAudioPosition = -1L
        val iterator = file.frames(reader, part.position, setOfNotNull(videoTrack, audioTrack.takeIf { audio != null }) + textTracks)
        pendingKey = null
        while (iterator.hasNext()) {
            val frame = iterator.next()
            if (frame.track === videoTrack && frame.isKey && frame.timeUs >= part.startUs - TOLERANCE_US) {
                pendingKey = frame
                break
            }
        }
        frames = iterator
        nextIndex = index
    }

    private fun readSegment(index: Int): MediaSegment {
        val end = parts.getOrNull(index + 1)?.startUs
        val iterator = checkNotNull(frames)
        val pictures = ArrayList<VideoSample>()
        val sound = ArrayList<AacFrame>()
        val cues = List(textTracks.size) { StringBuilder() }
        pendingKey?.let { pictures += it.toSample() }
        pendingKey = null
        var reachedEnd = true
        var isDamaged = false
        while (true) {
            val frame = try {
                if (!iterator.hasNext()) break
                iterator.next()
            } catch (error: UnsupportedMediaException) {
                // What came before the damage is fine, and the next part starts afresh behind it.
                if (pictures.isEmpty()) throw error
                isDamaged = true
                break
            }
            if (frame.track === videoTrack) {
                if (end != null && frame.isKey && frame.timeUs >= end - TOLERANCE_US) {
                    pendingKey = frame
                    reachedEnd = false
                    break
                }
                pictures += frame.toSample()
            } else if (frame.track.type == 17) {
                val text = SubtitleText.fromBlock(frame.track, frame.data)
                if (text.isNotEmpty()) {
                    val until = frame.timeUs + (frame.durationUs.takeIf { it > 0 } ?: 3_000_000L)
                    cues[textTracks.indexOf(frame.track)].append(SubtitleText.time(frame.timeUs)).append(" --> ")
                        .append(SubtitleText.time(until)).append('\n').append(text).append("\n\n")
                }
            } else {
                sound += convertAudio(frame)
            }
        }
        if (reachedEnd) transcoder?.finish()?.let { sound += it }
        if (pictures.isEmpty()) throw UnsupportedMediaException("No picture in part $index")
        nextIndex = if (isDamaged) -1 else index + 1
        texts[index] = cues.map(StringBuilder::toString)
        return MediaSegment(index, pictures, sound)
    }

    private fun convertAudio(frame: MediaFrame): List<AacFrame> {
        val config = copiedAudio ?: return transcoder?.convert(frame.data, frame.timeUs).orEmpty()
        // Matroska rounds times to milliseconds; counting samples keeps the sound free of tiny gaps.
        val stored = frame.timeUs * config.sampleRate / 1_000_000
        val position = nextAudioPosition.takeIf {
            it >= 0 && (!frame.hasOwnTime || kotlin.math.abs(it - stored) < config.sampleRate / 20)
        } ?: stored
        nextAudioPosition = position + config.samplesPerFrame
        return listOf(AacFrame(position, frame.data))
    }

    private fun MediaFrame.toSample() = VideoSample(timeUs * 9 / 100, isKey, data)

    private fun planParts(): List<Part> {
        val cues = file.cuesFor(videoTrack)
        if (cues.isEmpty()) throw UnsupportedMediaException("No video index")
        val starts = ArrayList<CuePoint>()
        cues.forEach { cue ->
            if (starts.isEmpty() || cue.timeUs - starts.last().timeUs >= TARGET_US) starts += cue
        }
        val duration = maxOf(file.durationUs, cues.last().timeUs + 1_000_000)
        // A sliver at the end would only add a request.
        if (starts.size > 1 && duration - starts.last().timeUs < 1_000_000) starts.removeAt(starts.lastIndex)
        return starts.mapIndexed { index, cue ->
            Part(cue.timeUs, starts.getOrNull(index + 1)?.timeUs ?: duration, cue.clusterPosition)
        }
    }

    private fun audioByPreference(languages: List<String>): List<MatroskaTrack> {
        val candidates = file.tracks.filter(MatroskaTrack::isAudio)
        val main = candidates.filterNot { it.name.orEmpty().contains("commentary", ignoreCase = true) }.ifEmpty { candidates }
        val byDefault = main.sortedByDescending(MatroskaTrack::isDefault)
        val wanted = languages.flatMap { language -> byDefault.filter { sameLanguage(it.language, language) } }
        return (wanted + byDefault + candidates).distinct()
    }

    private fun sameLanguage(first: String?, second: String): Boolean {
        fun normal(code: String) = runCatching { Locale.forLanguageTag(code.replace('_', '-')).isO3Language }
            .getOrDefault(code).let { BIBLIOGRAPHIC[it] ?: it }
        return first != null && normal(first).isNotEmpty() && normal(first).equals(normal(second), ignoreCase = true)
    }

    /** Stereo AAC goes through untouched. More channels stay silent on many Cast devices. */
    private fun copyableAac(track: MatroskaTrack): AacConfig? {
        if (!track.codecId.startsWith("A_AAC") || track.codecPrivate.size < 2) return null
        return runCatching { AacConfig(track.codecPrivate) }.getOrNull()
            ?.takeIf { it.objectType == 2 && it.channelConfiguration in 1..2 }
    }

    private fun newTranscoder(track: MatroskaTrack): AudioTranscoder? =
        transcoderFor(AudioTrackInfo(track.codecId, track.codecPrivate, track.sampleRate, track.channels, track.bitDepth))

    companion object {
        operator fun invoke(
            source: ByteSource,
            cacheDir: File,
            preferredLanguages: List<String> = emptyList(),
            transcoderFor: (AudioTrackInfo) -> AudioTranscoder?,
        ): HlsConverter {
            val reader = SeekableReader(source)
            return try {
                HlsConverter(source, reader, cacheDir, preferredLanguages, transcoderFor)
            } catch (error: Throwable) {
                // Nobody else could close it.
                reader.close()
                throw error
            }
        }

        private const val MAX_AHEAD_BYTES = 400L * 1024 * 1024
        private const val MAX_STORED_BYTES = 600L * 1024 * 1024
        private const val MAX_SUBTITLES = 40
        private const val EXTERNAL_SLOTS = 4
        private const val SUBTITLE_WAIT_NS = 20_000_000_000L
        private val VTT_HEADER = Regex("""^WEBVTT[^\n]*\n""")
        private fun externalName(slot: Int) = "Addon ${slot + 1}"

        private const val TARGET_US = 4_000_000L
        private const val TOLERANCE_US = 600L
        /** About a minute, so that skipping back is instant. */
        private const val KEPT_BEHIND = 15
        private const val JUMP_WAIT_NS = 25_000_000_000L
        /** About half a minute, to ride out a slow moment of a download. */
        /** Pieces so close that waiting for them is quicker than starting to read elsewhere. */
        private const val LOOKAHEAD = 7
        /** About four minutes, to get over the times when a download is slow. */
        private const val STORED_AHEAD = 60
        private const val UNPACED_AHEAD = 15
        /** Times the speed at which the film plays. */
        private const val PACE = 3
        private val BIBLIOGRAPHIC = mapOf(
            "ger" to "deu", "fre" to "fra", "chi" to "zho", "dut" to "nld", "gre" to "ell", "cze" to "ces",
            "per" to "fas", "rum" to "ron", "slo" to "slk", "alb" to "sqi", "arm" to "hye", "baq" to "eus",
            "bur" to "mya", "geo" to "kat", "ice" to "isl", "mac" to "mkd", "may" to "msa", "tib" to "bod", "wel" to "cym",
        )
    }
}
