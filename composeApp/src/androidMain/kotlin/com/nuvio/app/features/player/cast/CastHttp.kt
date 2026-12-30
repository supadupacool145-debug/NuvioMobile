package com.nuvio.app.features.player.cast

import com.nuvio.app.features.player.cast.convert.ByteSource
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** HttpURLConnection does not follow redirects between http and https, which debrid links use. */
internal fun openFollowingRedirects(
    address: String,
    headers: Map<String, String>,
    range: String?,
    /** Told of every connection before it waits for an answer, so that waiting can be cut short. */
    onOpen: (HttpURLConnection) -> Unit = {},
): HttpURLConnection {
    var url = URL(address)
    val origin = url.host
    repeat(8) {
        val connection = url.openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15_000
        // A torrent can take a while to fetch the pieces of a new position.
        connection.readTimeout = 60_000
        connection.setRequestProperty("Accept-Encoding", "identity")
        headers.forEach { (name, value) ->
            val credential = name.equals("Authorization", true) || name.equals("Cookie", true)
            if (!name.equals("Range", true) && (!credential || url.host == origin)) {
                connection.setRequestProperty(name, value)
            }
        }
        range?.let { connection.setRequestProperty("Range", it) }
        onOpen(connection)
        val location = try {
            connection.getHeaderField("Location").takeIf { connection.responseCode in 300..399 }
        } catch (error: IOException) {
            connection.disconnect()
            throw error
        }
        if (location == null) return connection
        connection.disconnect()
        url = URL(url, location)
        if (url.protocol != "http" && url.protocol != "https") throw IOException("Unsupported redirect")
    }
    throw IOException("Too many redirects")
}

internal fun localFile(url: String): File? = when {
    url.startsWith("/") -> File(url)
    url.startsWith("file:") -> File(URI(url))
    else -> null
}

internal fun byteSource(url: String, headers: Map<String, String>): ByteSource =
    localFile(url)?.let(::FileByteSource) ?: HttpByteSource(url, headers)

private class FileByteSource(private val file: File) : ByteSource {
    override val length = file.length()
    override fun open(position: Long): InputStream = FileInputStream(file).also { it.channel.position(position) }
}

/** Reads ranges of a link, and picks up where it stopped when the connection drops. */
private class HttpByteSource(private val url: String, private val headers: Map<String, String>) : ByteSource {
    override val length: Long

    init {
        val connection = openFollowingRedirects(url, headers, "bytes=0-0")
        try {
            if (connection.responseCode != 206) throw IOException("No ranges: ${connection.responseCode}")
            length = connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: throw IOException("Unknown length")
        } finally {
            connection.disconnect()
        }
    }

    override fun open(position: Long): InputStream = object : InputStream() {
        private var at = position
        @Volatile private var connection: HttpURLConnection? = null
        private var isConnected = false
        private var failures = 0
        @Volatile private var closed = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            while (true) {
                if (closed) throw IOException("Closed")
                if (at >= length) return -1
                try {
                    if (!isConnected) connect()
                    val input = connection?.inputStream ?: throw IOException("Closed")
                    val read = input.read(buffer, offset, count)
                    if (read > 0) {
                        at += read
                        failures = 0
                        return read
                    }
                    throw IOException("Ended early")
                } catch (error: IOException) {
                    connection?.disconnect()
                    connection = null
                    isConnected = false
                    if (closed || ++failures > 4) throw error
                    Thread.sleep(500L * failures)
                }
            }
        }

        private fun connect() {
            val opened = openFollowingRedirects(url, headers, "bytes=$at-") {
                connection = it
                // Closed in the meantime, so nobody will cut this one short.
                if (closed) throw IOException("Closed")
            }
            val status = opened.responseCode
            if (status != 206 && !(status == 200 && at == 0L)) {
                opened.disconnect()
                throw IOException("Status $status")
            }
            connection = opened
            isConnected = true
            if (closed) {
                opened.disconnect()
                throw IOException("Closed")
            }
        }

        override fun close() {
            closed = true
            // Closing the stream instead would first read the rest of the response.
            connection?.disconnect()
            connection = null
        }
    }
}
