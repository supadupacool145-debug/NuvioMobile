package com.nuvio.app.features.player.cast.convert

import java.io.EOFException
import java.io.IOException
import java.util.zip.InflaterInputStream

/** The film itself is the problem, as opposed to a slow or broken connection. */
internal class UnsupportedMediaException(message: String) : IOException(message)

/** Something newer is wanted instead. */
internal class SupersededException(message: String) : IOException(message)

internal class MatroskaTrack(
    val number: Long,
    val type: Int,
    val codecId: String,
    val codecPrivate: ByteArray,
    val defaultDurationUs: Long,
    val isDefault: Boolean,
    val isForced: Boolean,
    val language: String?,
    val name: String?,
    val width: Int,
    val height: Int,
    val sampleRate: Int,
    val channels: Int,
    /** Bytes removed from the front of every frame, or null. */
    val strippedHeader: ByteArray?,
    val zlib: Boolean,
    val bitDepth: Int = 0,
) {
    val isVideo get() = type == 1
    val isAudio get() = type == 2
}

internal class CuePoint(val timeUs: Long, val clusterPosition: Long)

internal class MediaFrame(
    val track: MatroskaTrack,
    val timeUs: Long,
    val isKey: Boolean,
    val data: ByteArray,
    /** False for a frame that shares its block, and so its stored time, with the one before it. */
    val hasOwnTime: Boolean = true,
    /** 0 when the file does not say. */
    val durationUs: Long = 0L,
)

/** The parts of a Matroska or WebM file needed to repackage it: tracks, index, and frames in file order. */
internal class MatroskaFile private constructor(
    val tracks: List<MatroskaTrack>,
    private val cues: Map<Long, List<CuePoint>>,
    val durationUs: Long,
    private val timestampScale: Long,
    private val segmentEnd: Long,
) {
    fun cuesFor(track: MatroskaTrack): List<CuePoint> =
        cues[track.number].orEmpty().sortedBy(CuePoint::timeUs).distinctBy(CuePoint::timeUs)

    /** Frames of [wanted] tracks from the cluster at [position] to the end of the file. */
    fun frames(reader: SeekableReader, position: Long, wanted: Set<MatroskaTrack>): Iterator<MediaFrame> {
        reader.seek(position)
        return iterator {
            var clusterTime = 0L
            val byNumber = wanted.associateBy(MatroskaTrack::number)
            while (reader.position < segmentEnd) {
                val id: Long
                val size: Long
                try {
                    id = reader.readId()
                    size = reader.readSize()
                } catch (_: EOFException) {
                    break
                }
                when (id) {
                    ID_CLUSTER -> Unit // Its children follow directly.
                    ID_TIMESTAMP -> {
                        if (size !in 0..8) throw UnsupportedMediaException("Bad time")
                        clusterTime = reader.readBytes(size.toInt()).toUnsigned()
                    }
                    ID_SIMPLE_BLOCK, ID_BLOCK_GROUP -> {
                        val payload = try {
                            readWanted(reader, id, size, byNumber.keys)
                        } catch (_: EOFException) {
                            break
                        } ?: continue
                        if (id == ID_SIMPLE_BLOCK) {
                            yieldAll(parseBlock(payload, null, 0L, clusterTime, byNumber))
                        } else {
                            val children = payload.elements()
                            val block = children.firstOrNull { it.id == ID_BLOCK }?.data ?: continue
                            val duration = children.firstOrNull { it.id == ID_BLOCK_DURATION }?.data?.toUnsigned() ?: 0L
                            yieldAll(
                                parseBlock(
                                    block,
                                    children.none { it.id == ID_REFERENCE_BLOCK },
                                    duration * timestampScale / 1_000,
                                    clusterTime,
                                    byNumber,
                                ),
                            )
                        }
                    }
                    else -> {
                        if (size < 0 || size > segmentEnd - reader.position) break
                        reader.skip(size)
                    }
                }
            }
        }
    }

    /** The block, or null after skipping one that belongs to another track. */
    private fun readWanted(reader: SeekableReader, id: Long, size: Long, wanted: Set<Long>): ByteArray? {
        if (size < 0 || size > MAX_BLOCK_BYTES || size > segmentEnd - reader.position) {
            throw UnsupportedMediaException("Bad block size")
        }
        if (id == ID_BLOCK_GROUP || size < 8) return reader.readBytes(size.toInt())
        val head = reader.readBytes(8)
        if (EbmlCursor(head).readSize() !in wanted) {
            reader.skip(size - 8)
            return null
        }
        return head + reader.readBytes((size - 8).toInt())
    }

    private fun parseBlock(
        block: ByteArray,
        groupIsKey: Boolean?,
        durationUs: Long,
        clusterTime: Long,
        tracks: Map<Long, MatroskaTrack>,
    ): List<MediaFrame> {
        val cursor = EbmlCursor(block)
        val track = tracks[cursor.readSize()] ?: return emptyList()
        val relative = ((cursor.next() shl 8) or cursor.next()).toShort().toInt()
        val flags = cursor.next()
        val timeUs = (clusterTime + relative) * timestampScale / 1_000
        val isKey = groupIsKey ?: (flags and 0x80 != 0)
        val sizes: List<Int> = when ((flags shr 1) and 3) {
            0 -> listOf(cursor.remaining)
            1 -> {
                val count = cursor.next() + 1
                val known = List(count - 1) {
                    var total = 0
                    while (true) {
                        val value = cursor.next()
                        total += value
                        if (value != 255) break
                    }
                    total
                }
                known + (cursor.remaining - known.sum())
            }
            2 -> {
                val count = cursor.next() + 1
                List(count) { cursor.remaining / count }
            }
            else -> {
                val count = cursor.next() + 1
                val known = ArrayList<Int>()
                if (count > 1) known += cursor.readSize().toInt()
                repeat(count - 2) { known += known.last() + cursor.readSignedSize().toInt() }
                known + (cursor.remaining - known.sum())
            }
        }
        return sizes.mapIndexed { index, size ->
            MediaFrame(
                track = track,
                timeUs = timeUs + index * track.defaultDurationUs,
                isKey = isKey,
                data = restore(track, cursor.take(size)),
                hasOwnTime = index == 0,
                durationUs = durationUs,
            )
        }
    }

    private fun restore(track: MatroskaTrack, data: ByteArray): ByteArray = when {
        track.zlib -> InflaterInputStream(data.inputStream()).use { it.readBytes() }
        track.strippedHeader != null -> track.strippedHeader + data
        else -> data
    }

    companion object {
        private const val ID_EBML = 0x1A45DFA3L
        private const val ID_SEGMENT = 0x18538067L
        private const val ID_SEEK_HEAD = 0x114D9B74L
        private const val ID_INFO = 0x1549A966L
        private const val ID_TRACKS = 0x1654AE6BL
        private const val ID_CUES = 0x1C53BB6BL
        private const val ID_CLUSTER = 0x1F43B675L
        private const val ID_TIMESTAMP = 0xE7L
        private const val ID_SIMPLE_BLOCK = 0xA3L
        private const val ID_BLOCK_GROUP = 0xA0L
        private const val ID_BLOCK = 0xA1L
        private const val ID_REFERENCE_BLOCK = 0xFBL
        private const val ID_BLOCK_DURATION = 0x9BL
        private const val MAX_BLOCK_BYTES = 32L * 1024 * 1024
        private const val MAX_HEADER_BYTES = 32L * 1024 * 1024

        fun isMatroska(head: ByteArray): Boolean =
            head.size >= 4 && head.copyOf(4).toUnsigned() == ID_EBML

        fun parse(reader: SeekableReader): MatroskaFile {
            if (reader.readId() != ID_EBML) throw UnsupportedMediaException("Not a Matroska file")
            reader.skip(reader.readSize())
            if (reader.readId() != ID_SEGMENT) throw UnsupportedMediaException("No segment")
            val segmentSize = reader.readSize()
            val segmentStart = reader.position
            val segmentEnd = if (segmentSize < 0) reader.length else minOf(segmentStart + segmentSize, reader.length)

            val seekPositions = HashMap<Long, Long>()
            var info: ByteArray? = null
            var tracks: ByteArray? = null
            var cues: ByteArray? = null
            while (reader.position < segmentEnd && (info == null || tracks == null || cues == null)) {
                val id = reader.readId()
                val size = reader.readSize()
                if (id == ID_CLUSTER || size < 0) break
                when (id) {
                    ID_SEEK_HEAD -> reader.header(size).elements().filter { it.id == 0x4DBBL }.forEach { seek ->
                        val children = seek.data.elements()
                        val target = children.firstOrNull { it.id == 0x53ABL }?.data?.toUnsigned()
                        val position = children.firstOrNull { it.id == 0x53ACL }?.data?.toUnsigned()
                        if (target != null && position != null) seekPositions[target] = segmentStart + position
                    }
                    ID_INFO -> info = reader.header(size)
                    ID_TRACKS -> tracks = reader.header(size)
                    ID_CUES -> cues = reader.header(size)
                    else -> reader.skip(size)
                }
            }
            fun find(id: Long): ByteArray? = seekPositions[id]?.takeIf { it < segmentEnd }?.let { position ->
                reader.seek(position)
                if (reader.readId() == id) reader.header(reader.readSize()) else null
            }
            info = info ?: find(ID_INFO) ?: throw UnsupportedMediaException("No info")
            tracks = tracks ?: find(ID_TRACKS) ?: throw UnsupportedMediaException("No tracks")
            cues = cues ?: find(ID_CUES) ?: throw UnsupportedMediaException("No index")

            val infoElements = info.elements()
            val scale = infoElements.firstOrNull { it.id == 0x2AD7B1L }?.data?.toUnsigned() ?: 1_000_000L
            val duration = infoElements.firstOrNull { it.id == 0x4489L }?.data?.toFloat() ?: 0.0
            return MatroskaFile(
                // One track that cannot be read must not spoil the others.
                tracks = tracks.elements().filter { it.id == 0xAEL }.mapNotNull { track ->
                    try {
                        parseTrack(track.data)
                    } catch (_: UnsupportedMediaException) {
                        null
                    }
                },
                cues = parseCues(cues, scale, segmentStart),
                durationUs = (duration * scale / 1_000).toLong(),
                timestampScale = scale,
                segmentEnd = segmentEnd,
            )
        }

        private fun SeekableReader.header(size: Long): ByteArray {
            if (size !in 0..MAX_HEADER_BYTES) throw UnsupportedMediaException("Bad header size")
            return readBytes(size.toInt())
        }

        private fun parseCues(data: ByteArray, scale: Long, segmentStart: Long): Map<Long, List<CuePoint>> {
            val result = HashMap<Long, MutableList<CuePoint>>()
            data.elements().filter { it.id == 0xBBL }.forEach { point ->
                val children = point.data.elements()
                val time = children.firstOrNull { it.id == 0xB3L }?.data?.toUnsigned() ?: return@forEach
                children.filter { it.id == 0xB7L }.forEach { positions ->
                    val fields = positions.data.elements()
                    val track = fields.firstOrNull { it.id == 0xF7L }?.data?.toUnsigned()
                    val cluster = fields.firstOrNull { it.id == 0xF1L }?.data?.toUnsigned()
                    if (track != null && cluster != null) {
                        result.getOrPut(track, ::ArrayList) += CuePoint(time * scale / 1_000, segmentStart + cluster)
                    }
                }
            }
            return result
        }

        private fun parseTrack(data: ByteArray): MatroskaTrack {
            val fields = data.elements()
            fun field(id: Long) = fields.firstOrNull { it.id == id }?.data
            val video = field(0xE0L)?.elements().orEmpty()
            val audio = field(0xE1L)?.elements().orEmpty()
            var header: ByteArray? = null
            var zlib = false
            field(0x6D80L)?.elements().orEmpty().filter { it.id == 0x6240L }.forEach { encoding ->
                val parts = encoding.data.elements()
                if (parts.any { it.id == 0x5035L }) throw UnsupportedMediaException("Encrypted track")
                val compression = parts.firstOrNull { it.id == 0x5034L }?.data?.elements() ?: return@forEach
                when (val algorithm = compression.firstOrNull { it.id == 0x4254L }?.data?.toUnsigned() ?: 0L) {
                    0L -> zlib = true
                    3L -> header = compression.firstOrNull { it.id == 0x4255L }?.data
                    else -> throw UnsupportedMediaException("Compression $algorithm")
                }
            }
            return MatroskaTrack(
                number = field(0xD7L)?.toUnsigned() ?: 0L,
                type = field(0x83L)?.toUnsigned()?.toInt() ?: 0,
                codecId = field(0x86L)?.toText().orEmpty(),
                codecPrivate = field(0x63A2L) ?: ByteArray(0),
                defaultDurationUs = (field(0x23E383L)?.toUnsigned() ?: 0L) / 1_000,
                isDefault = (field(0x88L)?.toUnsigned() ?: 1L) != 0L,
                isForced = (field(0x55AAL)?.toUnsigned() ?: 0L) != 0L,
                language = (field(0x22B59DL) ?: field(0x22B59CL))?.toText() ?: "eng",
                name = field(0x536EL)?.toText(),
                width = video.firstOrNull { it.id == 0xB0L }?.data?.toUnsigned()?.toInt() ?: 0,
                height = video.firstOrNull { it.id == 0xBAL }?.data?.toUnsigned()?.toInt() ?: 0,
                sampleRate = audio.firstOrNull { it.id == 0xB5L }?.data?.toFloat()?.toInt() ?: 8_000,
                channels = audio.firstOrNull { it.id == 0x9FL }?.data?.toUnsigned()?.toInt() ?: 1,
                strippedHeader = header,
                zlib = zlib,
                bitDepth = audio.firstOrNull { it.id == 0x6264L }?.data?.toUnsigned()?.toInt() ?: 0,
            )
        }
    }
}

internal class EbmlElement(val id: Long, val data: ByteArray)

private fun ByteArray.elements(): List<EbmlElement> {
    val cursor = EbmlCursor(this)
    val result = ArrayList<EbmlElement>()
    while (cursor.remaining > 1) {
        val id = cursor.readId()
        val size = cursor.readSize()
        if (size < 0 || size > cursor.remaining) break
        result += EbmlElement(id, cursor.take(size.toInt()))
    }
    return result
}

private class EbmlCursor(private val bytes: ByteArray) {
    private var position = 0
    val remaining get() = bytes.size - position

    fun next(): Int {
        if (position >= bytes.size) throw UnsupportedMediaException("Damaged element")
        return bytes[position++].toInt() and 0xFF
    }

    fun take(count: Int): ByteArray {
        if (count < 0 || count > remaining) throw UnsupportedMediaException("Damaged element")
        return bytes.copyOfRange(position, position + count).also { position += count }
    }

    fun readId(): Long = readVint(::next, keepMarker = true)
    fun readSize(): Long = readVint(::next, keepMarker = false)

    /** The size differences used by EBML lacing. */
    fun readSignedSize(): Long {
        val start = position
        val value = readSize()
        val length = position - start
        return value - ((1L shl (7 * length - 1)) - 1)
    }
}

private fun SeekableReader.readId(): Long = readVint(::readByte, keepMarker = true)
private fun SeekableReader.readSize(): Long = readVint(::readByte, keepMarker = false)

/** An EBML variable-length number; -1 for a size that is marked unknown. */
private inline fun readVint(next: () -> Int, keepMarker: Boolean): Long {
    val first = next()
    if (first == 0) throw UnsupportedMediaException("Bad number")
    val length = Integer.numberOfLeadingZeros(first) - 23
    var value = (if (keepMarker) first else first and (0xFF shr length)).toLong()
    var allOnes = value == (0xFF shr length).toLong()
    repeat(length - 1) {
        val byte = next()
        if (byte != 0xFF) allOnes = false
        value = (value shl 8) or byte.toLong()
    }
    return if (!keepMarker && allOnes) -1L else value
}

private fun ByteArray.toUnsigned(): Long = fold(0L) { total, byte -> (total shl 8) or (byte.toLong() and 0xFF) }

private fun ByteArray.toFloat(): Double = when (size) {
    4 -> Float.fromBits(toUnsigned().toInt()).toDouble()
    8 -> Double.fromBits(toUnsigned())
    else -> 0.0
}

private fun ByteArray.toText(): String = String(this, Charsets.UTF_8).trimEnd('\u0000')
