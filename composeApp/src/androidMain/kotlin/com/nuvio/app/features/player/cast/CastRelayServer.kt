package com.nuvio.app.features.player.cast

import android.util.Log
import com.nuvio.app.features.player.cast.convert.HlsConverter
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Serves streams only this phone can open (torrents, downloads, links that need headers) to the TV
 * over the local network, and subtitles as WebVTT. Every path holds a random token.
 */
internal class CastRelayServer(private val address: InetAddress) {
    private sealed interface Entry {
        data class Remote(val url: String, val headers: Map<String, String>, val contentType: String) : Entry
        data class LocalFile(val file: File, val contentType: String) : Entry
        class Converted(val converter: HlsConverter) : Entry
        class Text(val body: ByteArray, val contentType: String) : Entry
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val server = ServerSocket(0, 16, address)

    val isAlive: Boolean get() = !server.isClosed
    val host: String get() = address.hostAddress.orEmpty()

    init {
        thread(name = "cast-relay", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    // Anything but closing passes, such as the phone being short of connections for a moment.
                    if (server.isClosed) break
                    Thread.sleep(200)
                    continue
                }
                sockets += socket
                thread(name = "cast-relay-client", isDaemon = true) {
                    try {
                        socket.use(::handle)
                    } catch (_: IOException) {
                        // The TV closes connections whenever it seeks.
                    } catch (error: Throwable) {
                        // One odd request, or too little memory for one, must not take the app down.
                        Log.w("NuvioCast", "Request failed", error)
                    } finally {
                        sockets -= socket
                    }
                }
            }
        }
    }

    fun addVideo(url: String, headers: Map<String, String>, contentType: String): String {
        val entry = localFile(url)?.let { Entry.LocalFile(it, contentType) } ?: Entry.Remote(url, headers, contentType)
        return publish(entry, "video")
    }

    /** The playlist of a converted film; [format] is one that the converter offers. */
    fun addConverted(converter: HlsConverter, format: String): String =
        publish(Entry.Converted(converter), "master-$format.m3u8")

    fun addSubtitle(webVtt: String): String =
        publish(Entry.Text(webVtt.toByteArray(), "text/vtt; charset=utf-8"), "subtitle.vtt")

    fun clear() = entries.clear()

    fun close() {
        entries.clear()
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }

    private fun publish(entry: Entry, name: String): String {
        val token = UUID.randomUUID().toString()
        entries[token] = entry
        return "http://$host:${server.localPort}/$token/$name"
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        val input = socket.getInputStream().buffered()
        val requestLine = input.readHttpLine()?.split(' ') ?: return
        if (requestLine.size < 2) return
        val headers = HashMap<String, String>()
        while (true) {
            val line = input.readHttpLine() ?: return
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        val method = requestLine[0]
        val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val path = requestLine[1].substringBefore('?').trim('/')
        val entry = entries[path.substringBefore('/')]
        when {
            method == "OPTIONS" -> output.writeHead(204, "No Content", emptyMap())
            method != "GET" && method != "HEAD" -> output.writeHead(405, "Method Not Allowed", mapOf("Content-Length" to "0"))
            entry == null -> output.writeHead(404, "Not Found", mapOf("Content-Length" to "0"))
            else -> when (entry) {
                is Entry.Text -> {
                    output.writeHead(200, "OK", mapOf("Content-Type" to entry.contentType, "Content-Length" to "${entry.body.size}"))
                    if (method == "GET") output.write(entry.body)
                }
                is Entry.Converted -> serveConverted(entry.converter, path.substringAfter('/', ""), method, output)
                is Entry.LocalFile -> serveFile(entry, method, headers["range"], output)
                is Entry.Remote -> serveRemote(entry, method, headers["range"], output)
            }
        }
        output.flush()
    }

    private fun serveConverted(converter: HlsConverter, name: String, method: String, output: OutputStream) {
        val format = name.substringAfterLast('.')
        if (format == "ts" || format == "m4s") {
            val piece = try {
                converter.segment(name.substringBefore('.').toIntOrNull() ?: -1, format)
            } catch (_: Exception) {
                // The player asks again, by when a slow download may have caught up.
                return output.writeHead(503, "Not Ready", mapOf("Content-Length" to "0"))
            }
            return serveSegment(piece, format, method, output)
        }
        val body: Pair<String, ByteArray> = try {
            when {
                name.startsWith("master-") -> PLAYLIST_TYPE to
                    converter.masterPlaylist(name.removePrefix("master-").removeSuffix(".m3u8")).toByteArray()
                name.startsWith("text-") -> {
                    val fields = name.substringBeforeLast('.').split('-')
                    if (format == "m3u8") {
                        PLAYLIST_TYPE to converter.subtitlePlaylist(fields[1], fields[2]).toByteArray()
                    } else {
                        "text/vtt; charset=utf-8" to converter.subtitleSegment(fields[1], fields[2].toInt(), fields[3]).toByteArray()
                    }
                }
                format == "m3u8" -> PLAYLIST_TYPE to converter.mediaPlaylist(name.removeSuffix(".m3u8")).toByteArray()
                name == "init.mp4" -> "video/mp4" to converter.initSegment()
                else -> return output.writeHead(404, "Not Found", mapOf("Content-Length" to "0"))
            }
        } catch (_: Exception) {
            return output.writeHead(503, "Not Ready", mapOf("Content-Length" to "0"))
        }
        output.writeHead(200, "OK", mapOf("Content-Type" to body.first, "Content-Length" to "${body.second.size}"))
        if (method == "GET") output.write(body.second)
    }

    private fun serveSegment(file: File, format: String, method: String, output: OutputStream) {
        // Straight from storage: a piece of a 4K film can be tens of megabytes.
        val input = try {
            file.inputStream()
        } catch (_: IOException) {
            return output.writeHead(503, "Not Ready", mapOf("Content-Length" to "0"))
        }
        input.use {
            val type = if (format == "ts") "video/mp2t" else "video/mp4"
            output.writeHead(200, "OK", mapOf("Content-Type" to type, "Content-Length" to "${it.channel.size()}"))
            if (method == "GET") it.copyTo(output, 64 * 1024)
        }
    }

    private fun serveFile(entry: Entry.LocalFile, method: String, range: String?, output: OutputStream) {
        if (!entry.file.isFile) return output.writeHead(404, "Not Found", mapOf("Content-Length" to "0"))
        val total = entry.file.length()
        val span = range?.let { parseByteRange(it, total) }
        if (range != null && span == null) {
            return output.writeHead(416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$total", "Content-Length" to "0"))
        }
        val first = span?.first ?: 0L
        val last = span?.last ?: (total - 1)
        val head = linkedMapOf(
            "Content-Type" to entry.contentType,
            "Accept-Ranges" to "bytes",
            "Content-Length" to "${last - first + 1}",
        )
        if (span != null) head["Content-Range"] = "bytes $first-$last/$total"
        output.writeHead(if (span != null) 206 else 200, if (span != null) "Partial Content" else "OK", head)
        if (method == "HEAD") return
        RandomAccessFile(entry.file, "r").use { file ->
            file.seek(first)
            val buffer = ByteArray(64 * 1024)
            var left = last - first + 1
            while (left > 0) {
                val read = file.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (read < 0) break
                output.write(buffer, 0, read)
                left -= read
            }
        }
    }

    private fun serveRemote(entry: Entry.Remote, method: String, range: String?, output: OutputStream) {
        val connection = try {
            openFollowingRedirects(entry.url, entry.headers, range)
        } catch (_: IOException) {
            return output.writeHead(502, "Bad Gateway", mapOf("Content-Length" to "0"))
        }
        try {
            val status = connection.responseCode
            val head = linkedMapOf("Content-Type" to entry.contentType)
            connection.getHeaderField("Content-Length")?.let { head["Content-Length"] = it }
            connection.getHeaderField("Content-Range")?.let { head["Content-Range"] = it }
            if (status == 206 || connection.getHeaderField("Accept-Ranges").equals("bytes", ignoreCase = true)) {
                head["Accept-Ranges"] = "bytes"
            }
            if (status >= 400) {
                head["Content-Length"] = "0"
                return output.writeHead(status, "Upstream Error", head)
            }
            output.writeHead(status, if (status == 206) "Partial Content" else "OK", head)
            if (method == "GET") connection.inputStream.use { it.copyTo(output, 64 * 1024) }
        } finally {
            connection.disconnect()
        }
    }
}

private const val PLAYLIST_TYPE = "application/x-mpegURL"

/** The inclusive span asked for by a single `bytes=` range, or null when it cannot be served. */
internal fun parseByteRange(header: String, total: Long): LongRange? {
    val spec = header.removePrefix("bytes=").substringBefore(',').trim()
    val from = spec.substringBefore('-').toLongOrNull()
    val to = spec.substringAfter('-', "").toLongOrNull()
    val span = when {
        from != null -> from..minOf(to ?: (total - 1), total - 1)
        to != null && to > 0 -> maxOf(0L, total - to)..(total - 1)
        else -> return null
    }
    return span.takeIf { it.first in 0 until total && it.first <= it.last }
}

private fun OutputStream.writeHead(status: Int, reason: String, headers: Map<String, String>) {
    val head = buildString {
        append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
        append("Access-Control-Allow-Origin: *\r\n")
        append("Access-Control-Allow-Headers: Content-Type, Accept-Encoding, Range\r\n")
        append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
        append("Connection: close\r\n\r\n")
    }
    write(head.toByteArray(Charsets.ISO_8859_1))
}

private fun InputStream.readHttpLine(): String? {
    val line = StringBuilder()
    while (true) {
        val value = read()
        if (value < 0) return line.toString().takeIf { it.isNotEmpty() }
        if (value == '\n'.code) return line.toString().removeSuffix("\r")
        if (line.length > 16_384) throw IOException("Header too long")
        line.append(value.toChar())
    }
}
