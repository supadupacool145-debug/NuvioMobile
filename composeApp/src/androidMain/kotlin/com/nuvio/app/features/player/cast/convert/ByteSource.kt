package com.nuvio.app.features.player.cast.convert

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** A file of known length that can be read from any position. */
interface ByteSource {
    val length: Long
    fun open(position: Long): InputStream
}

/** Reads forward and jumps by reopening the source, so that skipped parts are not downloaded. */
internal class SeekableReader(private val source: ByteSource) : Closeable {
    @Volatile private var input: InputStream? = null
    @Volatile private var isAborted = false
    @Volatile private var isClosed = false
    var position = 0L
        private set
    val length: Long get() = source.length

    fun seek(target: Long) {
        val ahead = target - position
        if (input != null && ahead in 0..MAX_READ_THROUGH) {
            skipByReading(ahead)
        } else if (input == null || ahead != 0L) {
            drop()
            position = target
        }
    }

    fun skip(count: Long) = seek(position + count)

    fun readByte(): Int {
        val value = stream().read()
        if (value < 0) throw EOFException()
        position++
        return value
    }

    fun readBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = stream().read(bytes, done, count - done)
            if (read < 0) throw EOFException()
            done += read
            position += read
        }
        return bytes
    }

    /** Lets go of the connection; the next read opens a new one. */
    fun drop() {
        input?.let { runCatching { it.close() } }
        input = null
    }

    /** From any thread: makes the reading going on fail, and all others until [allow]. */
    fun abort() {
        isAborted = true
        input?.let { runCatching { it.close() } }
    }

    fun allow() {
        isAborted = false
    }

    /** Like [abort], for good. */
    override fun close() {
        isClosed = true
        drop()
    }

    private fun stream(): InputStream {
        if (isAborted || isClosed) throw IOException("Reading was called off")
        input?.let { return it }
        val opened = source.open(position).buffered(256 * 1024)
        input = opened
        // Closing may have come in between, and would not have seen this one.
        if (isAborted || isClosed) {
            drop()
            throw IOException("Reading was called off")
        }
        return opened
    }

    private fun skipByReading(count: Long) {
        val buffer = ByteArray(minOf(count, 64 * 1024L).toInt())
        var left = count
        while (left > 0) {
            val read = stream().read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw EOFException()
            left -= read
            position += read
        }
    }

    private companion object {
        const val MAX_READ_THROUGH = 2L * 1024 * 1024
    }
}
