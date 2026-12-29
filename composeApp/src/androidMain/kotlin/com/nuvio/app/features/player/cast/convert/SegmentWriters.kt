package com.nuvio.app.features.player.cast.convert

/** Times in 90 kHz units; samples are in decoding order. */
internal class VideoSample(val pts: Long, val isKey: Boolean, val data: ByteArray)

/** [position] counts PCM samples from the start of the film. */
class AacFrame(val position: Long, val data: ByteArray)

internal class MediaSegment(
    val index: Int,
    val video: List<VideoSample>,
    val audio: List<AacFrame>,
)

internal interface SegmentWriter {
    val extension: String
    val contentType: String
    /** Bytes that must come before every segment, or null when segments stand alone. */
    fun header(): ByteArray?
    fun write(segment: MediaSegment): ByteArray
}

/** Matroska only stores presentation times. Decoding times are the same times in ascending order. */
private fun decodeTimes(samples: List<VideoSample>): LongArray = LongArray(samples.size) { samples[it].pts }.apply { sort() }

internal class Mp4SegmentWriter(
    private val video: VideoConfig,
    private val audio: AacConfig?,
    private val frameDuration: Long,
) : SegmentWriter {
    override val extension = "m4s"
    override val contentType = "video/mp4"

    override fun header(): ByteArray = ByteWriter(2_048).apply {
        box("ftyp") { text("iso5").int32(512).text("iso5iso6mp41") }
        box("moov") {
            box("mvhd") {
                int32(0).int32(0).int32(0).int32(1_000).int32(0).int32(0x10000).int16(0x100).zeros(10)
                matrix().zeros(24).int32(3)
            }
            track(VIDEO_ID, 90_000, "vide", video.width, video.height) {
                box("vmhd") { int32(1).zeros(8) }
                dataInformation()
                sampleTable {
                    box(if (video.isHevc) "hvc1" else "avc1") {
                        zeros(6).int16(1).zeros(16).int16(video.width).int16(video.height)
                        int32(0x480000).int32(0x480000).int32(0).int16(1).zeros(32).int16(24).int16(-1)
                        box(if (video.isHevc) "hvcC" else "avcC") { bytes(video.record) }
                    }
                }
            }
            if (audio != null) {
                track(AUDIO_ID, audio.sampleRate, "soun", 0, 0) {
                    box("smhd") { int32(0).int32(0) }
                    dataInformation()
                    sampleTable {
                        box("mp4a") {
                            zeros(6).int16(1).zeros(8).int16(minOf(audio.channelConfiguration, 2)).int16(16).int32(0)
                            int32(audio.sampleRate shl 16)
                            box("esds") {
                                val config = audio.specificConfig
                                int32(0)
                                int8(3).int8(23 + config.size).int16(AUDIO_ID).int8(0)
                                int8(4).int8(15 + config.size).int8(0x40).int8(0x15).zeros(3).int32(0).int32(0)
                                int8(5).int8(config.size).bytes(config)
                                int8(6).int8(1).int8(2)
                            }
                        }
                    }
                }
            }
            box("mvex") {
                box("trex") { int32(0).int32(VIDEO_ID).int32(1).zeros(12) }
                if (audio != null) box("trex") { int32(0).int32(AUDIO_ID).int32(1).zeros(12) }
            }
        }
    }.toByteArray()

    override fun write(segment: MediaSegment): ByteArray {
        val out = ByteWriter(segment.video.sumOf { it.data.size } + segment.audio.sumOf { it.data.size } + 64 * 1024)
        val offsets = ArrayList<Int>()
        var moofStart = 0
        out.box("moof") {
            moofStart = size - 8
            box("mfhd") { int32(0).int32(segment.index + 1) }
            if (segment.video.isNotEmpty()) {
                val dts = decodeTimes(segment.video)
                fragment(VIDEO_ID, dts[0]) {
                    // Version 1 for signed composition offsets.
                    int32(0x01000F01).int32(segment.video.size)
                    offsets += size
                    int32(0)
                    segment.video.forEachIndexed { index, sample ->
                        int32((if (index + 1 < dts.size) dts[index + 1] - dts[index] else frameDuration).toInt())
                        int32(sample.data.size)
                        int32(if (sample.isKey) 0x02000000 else 0x01010000)
                        int32((sample.pts - dts[index]).toInt())
                    }
                }
            }
            if (audio != null && segment.audio.isNotEmpty()) {
                fragment(AUDIO_ID, segment.audio[0].position) {
                    int32(0x00000301).int32(segment.audio.size)
                    offsets += size
                    int32(0)
                    segment.audio.forEach { int32(audio.samplesPerFrame).int32(it.data.size) }
                }
            }
        }
        var dataStart = out.size + 8 - moofStart
        val videoBytes = segment.video.sumOf { it.data.size }
        offsets.forEachIndexed { index, position ->
            out.setInt32(position, dataStart)
            if (index == 0 && segment.video.isNotEmpty()) dataStart += videoBytes
        }
        out.box("mdat") {
            segment.video.forEach { bytes(it.data) }
            if (audio != null) segment.audio.forEach { bytes(it.data) }
        }
        return out.toByteArray()
    }

    private inline fun ByteWriter.fragment(id: Int, start: Long, run: ByteWriter.() -> Unit) {
        box("traf") {
            box("tfhd") { int32(0x020000).int32(id) }
            box("tfdt") { int32(0x01000000).int64(maxOf(0L, start)) }
            box("trun") { run() }
        }
    }

    private inline fun ByteWriter.track(
        id: Int,
        timescale: Int,
        handler: String,
        width: Int,
        height: Int,
        media: ByteWriter.() -> Unit,
    ) {
        box("trak") {
            box("tkhd") {
                int32(3).int32(0).int32(0).int32(id).int32(0).int32(0).zeros(8).int32(0)
                int16(if (handler == "soun") 0x100 else 0).int16(0)
                matrix().int32(width shl 16).int32(height shl 16)
            }
            box("mdia") {
                box("mdhd") { int32(0).int32(0).int32(0).int32(timescale).int32(0).int16(0x55C4).int16(0) }
                box("hdlr") { int32(0).int32(0).text(handler).zeros(12).text("Nuvio").int8(0) }
                box("minf") { media() }
            }
        }
    }

    private fun ByteWriter.dataInformation() {
        box("dinf") { box("dref") { int32(0).int32(1).box("url ") { int32(1) } } }
    }

    private inline fun ByteWriter.sampleTable(entry: ByteWriter.() -> Unit) {
        box("stbl") {
            box("stsd") { int32(0).int32(1).entry() }
            box("stts") { int32(0).int32(0) }
            box("stsc") { int32(0).int32(0) }
            box("stsz") { int32(0).int32(0).int32(0) }
            box("stco") { int32(0).int32(0) }
        }
    }

    private fun ByteWriter.matrix(): ByteWriter =
        int32(0x10000).zeros(12).int32(0x10000).zeros(12).int32(0x40000000)

    private companion object {
        const val VIDEO_ID = 1
        const val AUDIO_ID = 2
    }
}

/** MPEG transport stream, the oldest and most widely played kind of HLS segment. H.264 only. */
internal class TsSegmentWriter(
    private val video: VideoConfig,
    private val audio: AacConfig?,
) : SegmentWriter {
    override val extension = "ts"
    override val contentType = "video/mp2t"
    private val counters = HashMap<Int, Int>()

    override fun header(): ByteArray? = null

    override fun write(segment: MediaSegment): ByteArray {
        val out = ByteWriter((segment.video.sumOf { it.data.size } + segment.audio.sumOf { it.data.size }) * 11 / 10 + 8_192)
        counters.clear()
        table(out, 0, ByteWriter().int8(0).int16(0xB00D).int16(1).int8(0xC1).int16(0).int16(1).int16(0xE000 or PMT_PID))
        val streams = ByteWriter().int8(0x1B).int16(0xE000 or VIDEO_PID).int16(0xF000)
        if (audio != null) streams.int8(0x0F).int16(0xE000 or AUDIO_PID).int16(0xF000)
        table(
            out,
            PMT_PID,
            ByteWriter().int8(2).int16(0xB000 or (13 + streams.size)).int16(1).int8(0xC1).int16(0)
                .int16(0xE000 or VIDEO_PID).int16(0xF000).bytes(streams.toByteArray()),
        )

        val dts = decodeTimes(segment.video)
        // A picture may not be decoded after it is shown, so decoding runs ahead by the reordering depth.
        val delay = segment.video.indices.maxOfOrNull { dts[it] - segment.video[it].pts }?.coerceAtLeast(0L) ?: 0L
        val audioTimes = segment.audio.map { it.position * 90_000 / audio!!.sampleRate }
        var nextAudio = 0
        segment.video.forEachIndexed { index, sample ->
            val decodeAt = minOf(dts[index] - delay, sample.pts)
            while (nextAudio < audioTimes.size && audioTimes[nextAudio] <= decodeAt) {
                nextAudio = writeAudio(out, segment.audio, audioTimes, nextAudio)
            }
            pes(out, VIDEO_PID, 0xE0, sample.pts, decodeAt, sample.isKey, annexB(sample), withClock = true, isLast = index == segment.video.lastIndex)
        }
        while (nextAudio < audioTimes.size) nextAudio = writeAudio(out, segment.audio, audioTimes, nextAudio)
        return out.toByteArray()
    }

    /** Groups a few frames in one packet, as one packet each would waste a tenth of the audio. */
    private fun writeAudio(out: ByteWriter, frames: List<AacFrame>, times: List<Long>, first: Int): Int {
        val end = minOf(first + 6, frames.size)
        val payload = ByteWriter(4_096)
        for (index in first until end) {
            payload.bytes(audio!!.adtsHeader(frames[index].data.size)).bytes(frames[index].data)
        }
        pes(out, AUDIO_PID, 0xC0, times[first], times[first], false, payload.toByteArray(), withClock = false, isLast = end == frames.size)
        return end
    }

    private fun annexB(sample: VideoSample): ByteArray {
        val out = ByteWriter(sample.data.size + video.parameterSets.size + 64)
        out.int32(1).int8(9).int8(0xF0)
        if (sample.isKey) out.bytes(video.parameterSets)
        var position = 0
        while (position + video.nalLengthSize <= sample.data.size) {
            var size = 0
            repeat(video.nalLengthSize) { size = (size shl 8) or (sample.data[position++].toInt() and 0xFF) }
            if (size < 0 || size > sample.data.size - position) break
            // The stream's own delimiters are replaced by the one above.
            if (size > 0 && sample.data[position].toInt() and 0x1F != 9) out.int32(1).bytes(sample.data, position, size)
            position += size
        }
        return out.toByteArray()
    }

    private fun pes(
        out: ByteWriter,
        pid: Int,
        streamId: Int,
        pts: Long,
        dts: Long,
        isKey: Boolean,
        payload: ByteArray,
        withClock: Boolean,
        isLast: Boolean,
    ) {
        val hasDts = dts != pts
        val headerSize = if (hasDts) 10 else 5
        val packetSize = 3 + headerSize + payload.size
        val header = ByteWriter(32).int8(0).int8(0).int8(1).int8(streamId)
            .int16(if (streamId == 0xE0 || packetSize > 0xFFFF) 0 else packetSize)
            .int8(0x80).int8(if (hasDts) 0xC0 else 0x80).int8(headerSize)
        header.timestamp(if (hasDts) 3 else 2, pts + START_OFFSET)
        if (hasDts) header.timestamp(1, dts + START_OFFSET)
        val head = header.toByteArray()

        val total = head.size + payload.size
        // Packet numbers wrap at 16. Ending every segment on 15 lets any segment follow any other.
        var packets = (total + (if (withClock) 8 else 0) + 183) / 184
        if (isLast) packets += (16 - ((counters[pid] ?: 0) + packets) % 16) % 16
        var sent = 0
        while (sent < total) {
            val first = sent == 0
            val clock = first && withClock
            var adaptation = if (clock) 8 else 0
            val left = total - sent
            packets--
            // Usually a full packet; as little as one byte while there are packets to spare.
            val carried = minOf(184 - adaptation, maxOf(1, left - packets * 184))
            adaptation = 184 - carried
            out.int8(0x47).int16((if (first) 0x4000 else 0) or pid)
            out.int8((if (adaptation > 0) 0x30 else 0x10) or nextCounter(pid))
            if (adaptation > 0) {
                out.int8(adaptation - 1)
                if (adaptation > 1) {
                    out.int8((if (clock) 0x10 else 0) or (if (first && isKey) 0x40 else 0))
                    var written = 2
                    if (clock) {
                        val base = maxOf(0L, dts + START_OFFSET - CLOCK_LEAD)
                        out.int32((base shr 1).toInt()).int16((((base and 1) shl 15) or 0x7E00).toInt())
                        written += 6
                    }
                    repeat(adaptation - written) { out.int8(0xFF) }
                }
            }
            var room = 184 - adaptation
            if (sent < head.size) {
                val count = minOf(room, head.size - sent)
                out.bytes(head, sent, count)
                sent += count
                room -= count
            }
            if (room > 0) {
                val count = minOf(room, total - sent)
                out.bytes(payload, sent - head.size, count)
                sent += count
            }
        }
    }

    private fun ByteWriter.timestamp(prefix: Int, value: Long): ByteWriter =
        int8((prefix shl 4) or ((value shr 29).toInt() and 0x0E) or 1)
            .int16(((value shr 14).toInt() and 0xFFFE) or 1)
            .int16(((value shl 1).toInt() and 0xFFFE) or 1)

    private fun table(out: ByteWriter, pid: Int, section: ByteWriter) {
        val body = section.toByteArray()
        out.int8(0x47).int16(0x4000 or pid).int8(0x10 or nextCounter(pid)).int8(0)
        out.bytes(body).int32(crc32(body))
        repeat(183 - body.size - 4) { out.int8(0xFF) }
    }

    private fun nextCounter(pid: Int): Int {
        val value = counters[pid] ?: 0
        counters[pid] = (value + 1) and 0xF
        return value
    }

    private fun crc32(data: ByteArray): Int {
        var crc = -1
        data.forEach { byte ->
            crc = crc xor (byte.toInt() shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }

    companion object {
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x100
        private const val AUDIO_PID = 0x101
        /** Leaves room for decoding times before the first picture. */
        const val START_OFFSET = 126_000L
        private const val CLOCK_LEAD = 45_000L
    }
}
