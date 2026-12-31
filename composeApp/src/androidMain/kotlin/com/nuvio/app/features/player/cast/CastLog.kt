package com.nuvio.app.features.player.cast

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** What happened while casting, kept over restarts so that a dropout can be looked into afterwards. */
internal object CastLog {
    private const val MAX_BYTES = 200_000L
    private val links = Regex("(?i)\\b(?:https?://|magnet:)\\S+")
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "nuvio-log").apply { isDaemon = true } }
    @Volatile private var file: File? = null

    fun initialize(directory: File) {
        file = File(directory, "cast-log.txt")
        add("App started")
    }

    fun add(message: String, error: Throwable? = null) {
        if (error == null) Log.i("NuvioCast", message) else Log.w("NuvioCast", message, error)
        val target = file ?: return
        val at = Date()
        writer.execute {
            runCatching {
                if (target.length() > MAX_BYTES) target.writeText(target.readText().takeLast((MAX_BYTES / 2).toInt()))
                val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(at)
                // Stream links can hold account keys, and this file is meant to be shared.
                val line = "$message${error?.let { " ($it)" }.orEmpty()}".replace(links, "[link]")
                target.appendText("$time $line\n")
            }
        }
    }

    fun recent(): String = runCatching { file?.readText()?.takeLast(60_000) }.getOrNull().orEmpty()
}
