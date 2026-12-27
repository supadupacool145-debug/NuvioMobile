package com.nuvio.app.features.player.cast.convert

/** What both container formats need to know about the video. */
internal class VideoConfig(track: MatroskaTrack) {
    val isHevc = track.codecId == "V_MPEGH/ISO/HEVC"
    val record: ByteArray = track.codecPrivate
    val width = track.width
    val height = track.height

    /** RFC 6381 name, as playlists give it. */
    val codecs: String
    val nalLengthSize: Int

    /** SPS and PPS with start codes, H.264 only. */
    val parameterSets: ByteArray

    init {
        if (record.size < 7) throw UnsupportedMediaException("No video configuration")
        if (isHevc) {
            if (record.size < 23) throw UnsupportedMediaException("No video configuration")
            nalLengthSize = (record[21].toInt() and 3) + 1
            codecs = hevcCodecs(record)
            parameterSets = ByteArray(0)
        } else {
            nalLengthSize = (record[4].toInt() and 3) + 1
            codecs = "avc1.%02X%02X%02X".format(java.util.Locale.ROOT, record[1], record[2], record[3])
            val out = ByteWriter()
            var position = 5
            repeat(2) { set ->
                val count = record[position++].toInt() and if (set == 0) 0x1F else 0xFF
                repeat(count) {
                    val size = ((record[position].toInt() and 0xFF) shl 8) or (record[position + 1].toInt() and 0xFF)
                    out.int32(1).bytes(record, position + 2, size)
                    position += 2 + size
                }
            }
            parameterSets = out.toByteArray()
        }
    }

    private fun hevcCodecs(record: ByteArray): String {
        val profileByte = record[1].toInt() and 0xFF
        val space = listOf("", "A", "B", "C")[profileByte shr 6]
        val tier = if (profileByte and 0x20 != 0) "H" else "L"
        val compatibility = (2..5).fold(0) { total, i -> (total shl 8) or (record[i].toInt() and 0xFF) }
        val constraints = record.copyOfRange(6, 12).dropLastWhile { it.toInt() == 0 }
            .joinToString("") { ".%X".format(java.util.Locale.ROOT, it) }
        return "hvc1.$space${profileByte and 0x1F}." +
            Integer.toHexString(Integer.reverse(compatibility)).uppercase() +
            ".$tier${record[12].toInt() and 0xFF}$constraints"
    }

    companion object {
        fun supports(track: MatroskaTrack): Boolean = track.isVideo &&
            (track.codecId == "V_MPEG4/ISO/AVC" || track.codecId == "V_MPEGH/ISO/HEVC")
    }
}

/** An AAC stream described by its AudioSpecificConfig. */
class AacConfig(val specificConfig: ByteArray) {
    val objectType: Int
    val sampleRate: Int
    val channelConfiguration: Int
    val samplesPerFrame: Int

    init {
        val bits = BitReader(specificConfig)
        var type = bits.read(5)
        val rate = bits.readSampleRate()
        val channels = bits.read(4)
        if (type == 5 || type == 29) {
            // SBR is signalled around the core stream, which is what frames are counted in.
            bits.readSampleRate()
            type = bits.read(5)
        }
        objectType = type
        sampleRate = rate
        channelConfiguration = channels
        samplesPerFrame = if (bits.remaining > 0 && bits.read(1) == 1) 960 else 1024
    }

    val codecs get() = "mp4a.40.2"

    /** ADTS can only name the common object types, rates and layouts. */
    val fitsAdts get() = objectType in 1..4 && channelConfiguration in 1..7 && sampleRate in SAMPLE_RATES &&
        samplesPerFrame == 1024

    fun adtsHeader(frameSize: Int): ByteArray {
        val total = frameSize + 7
        val rate = SAMPLE_RATES.indexOf(sampleRate)
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            (((objectType - 1) shl 6) or (rate shl 2) or (channelConfiguration shr 2)).toByte(),
            (((channelConfiguration and 3) shl 6) or (total shr 11)).toByte(),
            (total shr 3).toByte(),
            (((total and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    companion object {
        val SAMPLE_RATES = listOf(
            96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350,
        )

        private fun BitReader.readSampleRate(): Int {
            val index = read(4)
            return if (index == 15) read(24) else SAMPLE_RATES.getOrNull(index)
                ?: throw UnsupportedMediaException("Bad AAC sample rate")
        }
    }
}

internal class BitReader(private val bytes: ByteArray) {
    private var position = 0
    val remaining get() = bytes.size * 8 - position

    fun read(count: Int): Int {
        var value = 0
        repeat(count) {
            if (remaining <= 0) throw UnsupportedMediaException("Short configuration")
            value = (value shl 1) or ((bytes[position shr 3].toInt() shr (7 - (position and 7))) and 1)
            position++
        }
        return value
    }
}

internal class ByteWriter(capacity: Int = 256) {
    private var bytes = ByteArray(capacity)
    var size = 0
        private set

    fun int8(value: Int): ByteWriter {
        reserve(1)
        bytes[size++] = value.toByte()
        return this
    }

    fun int16(value: Int): ByteWriter = int8(value shr 8).int8(value)
    fun int32(value: Int): ByteWriter = int16(value shr 16).int16(value)
    fun int64(value: Long): ByteWriter = int32((value shr 32).toInt()).int32(value.toInt())
    fun zeros(count: Int): ByteWriter { reserve(count); size += count; return this }
    fun text(value: String): ByteWriter = bytes(value.toByteArray(Charsets.ISO_8859_1))

    fun bytes(source: ByteArray, offset: Int = 0, count: Int = source.size): ByteWriter {
        reserve(count)
        source.copyInto(bytes, size, offset, offset + count)
        size += count
        return this
    }

    fun setInt32(position: Int, value: Int) {
        repeat(4) { bytes[position + it] = (value shr (24 - 8 * it)).toByte() }
    }

    /** An MP4 box: length, name, then what [content] writes. */
    inline fun box(name: String, content: ByteWriter.() -> Unit): ByteWriter {
        val start = size
        int32(0).text(name)
        content()
        setInt32(start, size - start)
        return this
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    private fun reserve(count: Int) {
        if (size + count > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + count))
    }
}
