package com.nuvio.app.features.player.cast

import java.net.URI

private val ContentTypes = mapOf(
    "m3u8" to "application/x-mpegURL",
    "mpd" to "application/dash+xml",
    "mkv" to "video/x-matroska",
    "webm" to "video/webm",
    "ts" to "video/mp2t",
    "m2ts" to "video/mp2t",
)

internal fun castContentType(url: String, streamType: String?, filename: String?): String {
    val path = runCatching { URI(url).path }.getOrNull() ?: url.substringBefore('?')
    listOf(path, filename.orEmpty()).forEach { name ->
        ContentTypes[name.substringAfterLast('.', "").lowercase()]?.let { return it }
    }
    return when (streamType?.lowercase()) {
        "hls", "m3u8" -> "application/x-mpegURL"
        "dash", "mpd" -> "application/dash+xml"
        else -> "video/mp4"
    }
}

/** Playlists point to other files, so relaying the playlist alone would not help. */
internal fun canRelay(contentType: String): Boolean =
    contentType != "application/x-mpegURL" && contentType != "application/dash+xml"

/** Streams with an address that means nothing to the TV: the torrent engine and downloaded files. */
internal fun isPhoneOnlySource(url: String?): Boolean {
    if (url == null) return false
    if (url.startsWith("/") || url.startsWith("file:")) return true
    val host = runCatching { URI(url).host }.getOrNull()?.trim('[', ']') ?: return false
    return host == "localhost" || host == "::1" || host.startsWith("127.")
}
