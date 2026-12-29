package com.nuvio.app.features.player.cast.convert

import java.io.Closeable
import java.io.File
import java.util.Locale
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
)

/**
 * Presents a Matroska file as an HLS stream. The picture is only repackaged; sound that Cast devices
 * do not play is converted to stereo AAC. Segments are made when they are asked for, and one ahead.
 */
class HlsConverter(
    private val source: ByteSource,
    private val cacheDir: File,
    preferredLanguages: List<String> = emptyList(),
    private val transcoderFor: (AudioTrackInfo) -> AudioTranscoder?,
) : Closeable {
    private class Part(val startUs: Long, val endUs: Long, val position: Long)

    private val reader = SeekableReader(source)
    private val file = MatroskaFile.parse(reader)
    private val videoTrack = file.tracks.firstOrNull(VideoConfig::supports)
        ?: throw UnsupportedMediaException("No H.264 or HEVC video")
    private val video = VideoConfig(videoTrack)
    private val audioTrack = chooseAudio(preferredLanguages)
    private val copiedAudio = audioTrack?.let(::copyableAac)
    private val audio: AacConfig?
    private var transcoder: AudioTranscoder? = null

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
    @Volatile private var lastRequested = 0
    @Volatile private var producing = -1

    val isHevc: Boolean get() = video.isHevc
    val durationMs: Long get() = parts.last().endUs / 1_000
    val description: String

    init {
        audio = copiedAudio ?: audioTrack?.let { track ->
            transcoder = newTranscoder(track)
            transcoder?.config
        }
        writers = buildMap {
            if (!video.isHevc && audio?.fitsAdts != false) put("ts", TsSegmentWriter(video, audio))
            put("m4s", Mp4SegmentWriter(video, audio, frameDuration))
        }
        description = "${video.codecs} ${video.width}x${video.height}, audio ${audioTrack?.codecId ?: "none"} " +
            when {
                copiedAudio != null -> "copied"
                audio != null -> "converted"
                else -> "dropped"
            } + ", ${parts.size} segments"
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
    }

    val canUseTs: Boolean get() = "ts" in writers

    /** The playlist to open; [format] is `ts` or `m4s`. */
    fun masterPlaylist(format: String): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
        val seconds = (parts.last().endUs / 1_000_000).coerceAtLeast(1)
        append("#EXT-X-STREAM-INF:BANDWIDTH=${(source.length * 8 / seconds).coerceIn(1_000_000, 200_000_000)}")
        append(",CODECS=\"").append(listOfNotNull(video.codecs, audio?.codecs).joinToString(",")).append('"')
        if (video.width > 0) append(",RESOLUTION=${video.width}x${video.height}")
        append('\n').append("$format.m3u8\n")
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

    /** Makes the segment at [positionMs] ready, so that the TV does not wait for it. */
    fun prepare(positionMs: Long, format: String) {
        val target = parts.indexOfLast { it.startUs <= positionMs * 1_000 }.coerceAtLeast(0)
        segment(target, format)
    }

    fun segment(index: Int, format: String): File {
        if (index !in parts.indices || format !in writers) throw UnsupportedMediaException("No such segment")
        lastRequested = index
        // A finished segment must not wait for the one being made, which can take long on a slow download.
        val result = finished(index, format) ?: run {
            // After a jump, what is being made is no longer wanted.
            if (producing.let { it >= 0 && index !in it..it + LOOKAHEAD }) reader.close()
            synchronized(lock) { produce(index, format) }
        }
        if (!closed) runCatching { ahead.execute { produceAhead(index, format) } }
        return result
    }

    private fun finished(index: Int, format: String): File? = File(cacheDir, "$index.$format").takeIf(File::isFile)

    private fun produceAhead(index: Int, format: String) {
        for (next in index + 1..minOf(index + LOOKAHEAD, parts.lastIndex)) {
            if (closed || lastRequested != index) return
            if (finished(next, format) != null) continue
            val made = runCatching {
                synchronized(lock) {
                    // Only onwards from the last segment; anything else would mean reading twice.
                    if (closed || lastRequested != index || nextIndex != next) false
                    else produce(next, format).isFile
                }
            }.getOrDefault(false)
            if (!made) return
        }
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
        producing = index
        try {
            if (nextIndex != index) restartAt(index)
            val segment = readSegment(index)
            val partial = File(cacheDir, "$index.$format.part")
            partial.writeBytes(writers.getValue(format).write(segment))
            partial.renameTo(target)
        } catch (error: Exception) {
            nextIndex = -1
            reader.close()
            throw error
        } finally {
            producing = -1
        }
        cacheDir.listFiles().orEmpty().filter { file ->
            val number = file.name.substringBefore('.').toIntOrNull() ?: return@filter false
            number < lastRequested - KEPT_BEHIND || number > lastRequested + LOOKAHEAD + 1
        }.forEach(File::delete)
        return target
    }

    private fun restartAt(index: Int) {
        val part = parts[index]
        if (audioTrack != null && copiedAudio == null && audio != null) {
            transcoder?.close()
            transcoder = newTranscoder(audioTrack)
        }
        nextAudioPosition = -1L
        val iterator = file.frames(reader, part.position, setOfNotNull(videoTrack, audioTrack.takeIf { audio != null }))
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
        pendingKey?.let { pictures += it.toSample() }
        pendingKey = null
        var reachedEnd = true
        while (iterator.hasNext()) {
            val frame = iterator.next()
            if (frame.track === videoTrack) {
                if (end != null && frame.isKey && frame.timeUs >= end - TOLERANCE_US) {
                    pendingKey = frame
                    reachedEnd = false
                    break
                }
                pictures += frame.toSample()
            } else {
                sound += convertAudio(frame)
            }
        }
        if (reachedEnd) transcoder?.finish()?.let { sound += it }
        nextIndex = index + 1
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

    private fun chooseAudio(languages: List<String>): MatroskaTrack? {
        val candidates = file.tracks.filter(MatroskaTrack::isAudio)
        val main = candidates.filterNot { it.name.orEmpty().contains("commentary", ignoreCase = true) }.ifEmpty { candidates }
        languages.forEach { wanted ->
            main.filter { sameLanguage(it.language, wanted) }.let { matches ->
                (matches.firstOrNull(MatroskaTrack::isDefault) ?: matches.firstOrNull())?.let { return it }
            }
        }
        return main.firstOrNull(MatroskaTrack::isDefault) ?: main.firstOrNull()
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
        transcoderFor(AudioTrackInfo(track.codecId, track.codecPrivate, track.sampleRate, track.channels))

    private companion object {
        const val TARGET_US = 4_000_000L
        const val TOLERANCE_US = 600L
        const val KEPT_BEHIND = 3
        /** About half a minute, to ride out a slow moment of a download. */
        const val LOOKAHEAD = 7
        val BIBLIOGRAPHIC = mapOf(
            "ger" to "deu", "fre" to "fra", "chi" to "zho", "dut" to "nld", "gre" to "ell", "cze" to "ces",
            "per" to "fas", "rum" to "ron", "slo" to "slk", "alb" to "sqi", "arm" to "hye", "baq" to "eus",
            "bur" to "mya", "geo" to "kat", "ice" to "isl", "mac" to "mkd", "may" to "msa", "tib" to "bod", "wel" to "cym",
        )
    }
}
