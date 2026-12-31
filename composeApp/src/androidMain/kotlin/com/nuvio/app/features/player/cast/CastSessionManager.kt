package com.nuvio.app.features.player.cast

import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.TextTrackStyle
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastReasonCodes
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.SubtitleTrack
import com.nuvio.app.features.player.cast.convert.HlsConverter
import com.nuvio.app.features.player.cast.convert.MatroskaFile
import com.nuvio.app.features.player.cast.convert.UnsupportedMediaException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SubtitleTrackId = 1L

/** One way to offer a stream to the TV. */
private sealed interface Delivery {
    val contentType: String

    /** The TV fetches the link itself. */
    data class Direct(override val contentType: String) : Delivery

    /** The phone passes the file on unchanged. */
    data class Relayed(override val contentType: String) : Delivery

    /** The phone repackages the film as HLS. */
    class Converted(val converter: HlsConverter, val format: String) : Delivery {
        override val contentType = "application/x-mpegURL"
    }
}

/** Owns the Cast session. Everything here runs on the main thread, as the Cast SDK requires. */
internal object CastSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableConnection = MutableStateFlow(CastConnection())
    val connection: StateFlow<CastConnection> = mutableConnection.asStateFlow()

    private val mutableFailed = MutableStateFlow(false)
    /** The TV refused the current stream in every way it was offered. */
    val failed: StateFlow<Boolean> = mutableFailed.asStateFlow()

    private val mutableDownloadFailed = MutableStateFlow(false)
    /** [failed] because the phone could not get the film, rather than because of the TV. */
    val downloadFailed: StateFlow<Boolean> = mutableDownloadFailed.asStateFlow()

    private val mutablePreparing = MutableStateFlow(false)
    /** The phone is still reading or converting before the TV can start. */
    val preparing: StateFlow<Boolean> = mutablePreparing.asStateFlow()

    private val mutableHeadStart = MutableStateFlow<Int?>(null)
    /** Percent of what is loaded ahead before the film starts or goes on; null when it does not wait for that. */
    val headStart: StateFlow<Int?> = mutableHeadStart.asStateFlow()

    /** What the film consists of and what the TV answered, for finding out why something failed. */
    var details: String = ""
        private set

    private var appContext: Context? = null
    private var session: CastSession? = null
    private var relay: CastRelayServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var loadJob: Job? = null
    private var request: CastRequest? = null
    private var subtitleUrl: String? = null
    private var attempt = 0
    private var deliveries: List<Delivery> = emptyList()
    private var loadSettled = false
    private var usesRelay = false

    // Subtitles: an external file goes before a track of the film. -1 is none.
    private var embeddedIndex = -1
    private var externalName: String? = null
    private var appliedSubtitle: String? = null
    private var lastPositionMs = 0L

    private val mutableReconnecting = MutableStateFlow(false)
    /** The TV dropped out by itself and is being called back. */
    val reconnecting: StateFlow<Boolean> = mutableReconnecting.asStateFlow()
    private var reconnectJob: Job? = null
    private var routeId: String? = null
    private var seekJob: Job? = null
    private var pendingSeekMs: Long? = null
    /** A jump was sent and the TV has not started again yet. */
    private var settling = false
    private val intent = CastPlayIntent()
    /** The TV ran out of film and is paused until there is enough again for more than a moment. */
    private var holdJob: Job? = null
    /** Set before the TV hears of it, as its answer must not pass for someone pressing pause. */
    private var isHolding = false
    private var hasWarnedSlow = false
    private var playerOpen = false
    private var lastDurationMs = 0L
    private var loadedUrl: String? = null

    private val mutableSleeping = MutableStateFlow(false)
    /** The TV closed the film, usually during a pause. Pressing play calls it back. */
    val sleeping: StateFlow<Boolean> = mutableSleeping.asStateFlow()
    /** The current way of offering the film has played, so a later error is not about its format. */
    private var hasPlayed = false
    /** The file is being looked into. What changes meanwhile is picked up afterwards. */
    private var isPlanning = false
    /** Where the film being loaded will start. */
    private var loadPositionMs = 0L
    private var downloadTries = 0
    private var ticker: Job? = null
    private var stalledSince = 0L
    private var subtitleTries = 0
    private val recentDrops = ArrayDeque<Long>()
    /** Times when the TV's own cast app closed, as opposed to the connection. */
    private val recentClosings = ArrayDeque<Long>()
    private var ticks = 0
    private val recentBreaks = ArrayDeque<Long>()

    private val client: RemoteMediaClient? get() = session?.remoteMediaClient

    fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        CastLog.initialize(context.applicationContext.filesDir)
        // Pieces of films from a time when the app was closed or stopped in the middle of one.
        val leftovers = File(context.applicationContext.cacheDir, "cast").listFiles().orEmpty()
        if (leftovers.isNotEmpty()) scope.launch(Dispatchers.IO) { leftovers.forEach(File::deleteRecursively) }
        // Fails on phones without Google Play services, where casting is simply unavailable.
        runCatching {
            CastContext.getSharedInstance(context.applicationContext, Executors.newSingleThreadExecutor())
                .addOnSuccessListener { castContext ->
                    castContext.sessionManager.addSessionManagerListener(SessionListener, CastSession::class.java)
                    castContext.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let(::onConnected)
                }
                .addOnFailureListener { CastLog.add("Cast is unavailable", it) }
        }.onFailure { CastLog.add("Cast is unavailable", it) }
    }

    fun play(next: CastRequest, subtitle: String?, playWhenReady: Boolean) {
        playerOpen = true
        val sameStream = request?.let { it.sourceUrl == next.sourceUrl && it.headers == next.headers } == true
        val stillLoaded = client?.mediaStatus?.let { it.playerState != MediaStatus.PLAYER_STATE_IDLE } == true
        // Reopening the player on what the TV already plays takes control of it again.
        if (sameStream && stillLoaded && subtitle == subtitleUrl) return
        request = next
        subtitleUrl = subtitle
        attempt = 0
        details = ""
        downloadTries = 0
        hasPlayed = false
        hasWarnedSlow = false
        embeddedIndex = -1
        dropDeliveries()
        lastPositionMs = next.startPositionMs
        lastDurationMs = 0L
        loadedUrl = null
        intent.set(playWhenReady)
        if (mutableSleeping.value) {
            if (playWhenReady) wake()
            return
        }
        load(next.startPositionMs, playWhenReady)
    }

    fun setSubtitle(url: String?) {
        if (url == subtitleUrl || request == null) return
        subtitleUrl = url
        val remote = client ?: return
        if (isPlanning) return
        val converter = playingConverter()
        if (converter != null) {
            // The running stream has places for these, so there is nothing to load again.
            scope.launch {
                val text = url?.let { withContext(Dispatchers.IO) { fetchWebVtt(it) } }
                if (subtitleUrl != url || playingConverter() !== converter) return@launch
                val name = text?.let(converter::addExternalSubtitle)
                // All places are taken, and the TV remembers what was in them until it loads anew.
                if (text != null && name == null) return@launch load(currentPosition(), intent.wantsPlaying)
                externalName = name
                subtitleTries = 0
                applySubtitle()
            }
            return
        }
        load(currentPosition(), intent.wantsPlaying)
    }

    private fun currentPosition(): Long =
        pendingSeekMs ?: client?.approximateStreamPosition?.takeIf { it > 0L && loadSettled } ?: lastPositionMs

    /** The text subtitles inside the film. */
    fun subtitleTracks(): List<SubtitleTrack> = playingConverter()?.subtitles.orEmpty().mapIndexed { index, track ->
        SubtitleTrack(
            index = index,
            id = "cast-$index",
            label = track.name,
            language = track.language,
            isSelected = externalName == null && index == embeddedIndex,
            isForced = track.isForced,
        )
    }

    fun selectSubtitleTrack(index: Int) {
        if (playingConverter() == null) return
        embeddedIndex = index
        subtitleTries = 0
        applySubtitle()
    }

    private fun playingConverter(): HlsConverter? =
        (deliveries.getOrNull(attempt) as? Delivery.Converted)?.converter?.takeIf { loadSettled }

    /** Turns on the wanted track on the TV. Called again on every status until the TV knows its tracks. */
    private fun applySubtitle() {
        val converter = playingConverter() ?: return
        val wanted = externalName ?: converter.subtitles.getOrNull(embeddedIndex)?.name
        if (wanted == appliedSubtitle) return
        val remote = client ?: return
        val tracks = remote.mediaInfo?.mediaTracks.orEmpty()
        val texts = tracks.filter { it.type == MediaTrack.TYPE_TEXT }
        val others = remote.mediaStatus?.activeTrackIds.orEmptyIds().filter { id -> texts.none { it.id == id } }
        val target = wanted?.let { name ->
            val position = converter.subtitles.indexOfFirst { it.name == name }
            texts.firstOrNull { it.name == name } ?: texts.getOrNull(position).takeIf { position >= 0 } ?: return
        }
        appliedSubtitle = wanted
        CastLog.add("Subtitles: $wanted, track ${target?.id} of ${texts.size}")
        remote.setActiveMediaTracks((others + listOfNotNull(target?.id)).toLongArray()).setResultCallback { result ->
            // The next status from the TV brings another try.
            if (!result.status.isSuccess && appliedSubtitle == wanted && ++subtitleTries <= 3) appliedSubtitle = Unapplied
        }
    }

    private fun LongArray?.orEmptyIds(): List<Long> = this?.toList().orEmpty()

    fun resume() {
        intent.set(true)
        if (mutableSleeping.value) return wake()
        if (mutableFailed.value) {
            // Another try from the start, as links and downloads recover.
            attempt = 0
            details = ""
            downloadTries = 0
            dropDeliveries()
            return load(lastPositionMs, true)
        }
        // During a jump the TV starts by itself once the new place is ready.
        if (pendingSeekMs != null || isHolding) return
        val remote = client ?: return
        if (hasLetGo(remote)) {
            load(lastPositionMs, true)
        } else {
            remote.play()
        }
    }

    /** The TV closed the film, for example during a pause or at its end, but kept the connection. */
    private fun hasLetGo(remote: RemoteMediaClient): Boolean = loadSettled && !mutableFailed.value &&
        remote.mediaStatus.let { it == null || it.playerState == MediaStatus.PLAYER_STATE_IDLE }

    fun pause() {
        intent.set(false)
        client?.pause()
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        if (mutableSleeping.value || mutableReconnecting.value) {
            lastPositionMs = target
            return
        }
        val remote = client ?: return
        if (hasLetGo(remote)) {
            lastPositionMs = target
            return
        }
        if (!loadSettled && request != null) {
            // Still on its way to the TV, so it starts at the new place instead.
            lastPositionMs = target
            loadPositionMs = target
            if (isPlanning) return
            seekJob?.cancel()
            seekJob = scope.launch {
                delay(400)
                load(target, intent.wantsPlaying)
            }
            return
        }
        val delivery = (deliveries.getOrNull(attempt) as? Delivery.Converted)?.takeIf { loadSettled }
        if (delivery == null) {
            remote.seek(MediaSeekOptions.Builder().setPosition(target).build())
            return
        }
        pendingSeekMs = target
        lastPositionMs = target
        cancelHold()
        seekJob?.cancel()
        mutablePreparing.value = false
        settling = true
        seekJob = scope.launch {
            // Several quick skips become one jump.
            delay(400)
            // TVs give up on a place that is not there soon, so it is made ready before they hear of it.
            if (!delivery.converter.isReady(target, delivery.format)) {
                if (!remote.isPaused) remote.pause()
                mutablePreparing.value = true
                val deadline = SystemClock.elapsedRealtime() + 120_000
                while (SystemClock.elapsedRealtime() < deadline) {
                    val ready = withContext(Dispatchers.IO) {
                        runCatching { delivery.converter.prepare(target, delivery.format) }
                            .onFailure { CastLog.add("Jump not ready: ${it.message}") }
                            .isSuccess
                    }
                    if (ready) break
                    delay(500)
                }
                loadAhead(delivery, target, maxWaitMs = 15_000)
                mutablePreparing.value = false
            }
            val state = if (intent.wantsPlaying) MediaSeekOptions.RESUME_STATE_PLAY else MediaSeekOptions.RESUME_STATE_PAUSE
            remote.seek(MediaSeekOptions.Builder().setPosition(target).setResumeState(state).build())
            // Until the TV reports the new place, the old one would flash up.
            delay(1_500)
            pendingSeekMs = null
            // It was paused for the jump, and some TVs need telling twice to go on.
            repeat(10) {
                if (!intent.wantsPlaying || remote.isPlaying) {
                    settling = false
                    return@launch
                }
                if (remote.isPaused) remote.play()
                delay(1_500)
            }
            settling = false
        }
    }

    private fun cancelHold() {
        holdJob?.cancel()
        holdJob = null
        isHolding = false
        mutableHeadStart.value = null
    }

    private fun cancelSeek() {
        cancelHold()
        seekJob?.cancel()
        seekJob = null
        pendingSeekMs = null
        settling = false
    }

    fun seekBy(offsetMs: Long) {
        if (mutableSleeping.value || mutableReconnecting.value) return seekTo(lastPositionMs + offsetMs)
        val remote = client ?: return
        val end = remote.streamDuration.takeIf { it > 0L } ?: Long.MAX_VALUE
        seekTo((currentPosition() + offsetMs).coerceIn(0L, end))
    }

    fun setSpeed(speed: Float) { client?.setPlaybackRate(speed.coerceIn(0.5f, 2f).toDouble()) }

    /** Ends playback that cannot outlive the player screen, because the phone itself was the source. */
    fun onPlayerClosed() {
        playerOpen = false
        cancelSeek()
        if (mutableSleeping.value) {
            // Another episode may follow at once; without one there is nothing left to come back to.
            scope.launch {
                delay(1_500)
                if (!playerOpen && mutableSleeping.value) onDisconnected()
            }
            return
        }
        if (!isPhoneOnlySource(request?.sourceUrl)) return
        loadJob?.cancel()
        isPlanning = false
        mutablePreparing.value = false
        client?.stop()
        request = null
        dropDeliveries()
        stopRelay()
    }

    fun snapshot(): PlayerPlaybackSnapshot {
        val remote = client
        val status = remote?.mediaStatus
        val stopped = PlayerPlaybackSnapshot(
            isLoading = false,
            durationMs = lastDurationMs,
            positionMs = lastPositionMs,
            bufferedPositionMs = lastPositionMs,
        )
        if (mutableSleeping.value || mutableFailed.value) return stopped
        if (remote == null || !loadSettled) {
            return PlayerPlaybackSnapshot(positionMs = lastPositionMs, durationMs = lastDurationMs)
        }
        val idle = status == null || status.playerState == MediaStatus.PLAYER_STATE_IDLE
        val ended = idle && status?.idleReason == MediaStatus.IDLE_REASON_FINISHED
        // An idle TV reports place 0, which would be saved as the progress.
        if (status == null || (idle && !ended)) return stopped
        val duration = remote.streamDuration.coerceAtLeast(0L)
        if (duration > 0L) lastDurationMs = duration
        if (remote.isPlaying && remote.approximateStreamPosition > 0L) hasPlayed = true
        pendingSeekMs?.let { target ->
            return PlayerPlaybackSnapshot(
                isLoading = true,
                isPlaying = intent.wantsPlaying,
                durationMs = duration,
                positionMs = target,
                bufferedPositionMs = target,
            )
        }
        val position = if (ended && duration > 0L) duration else remote.approximateStreamPosition.coerceAtLeast(0L)
        // A connection that just ended also says 0.
        if (!idle && position > 0L) lastPositionMs = position
        val starting = (settling || isHolding) && intent.wantsPlaying
        return PlayerPlaybackSnapshot(
            isLoading = (starting && !remote.isPlaying) || remote.isBuffering || remote.isLoadingNextItem ||
                status.playerState == MediaStatus.PLAYER_STATE_LOADING,
            isPlaying = remote.isPlaying || starting,
            isEnded = ended,
            durationMs = duration,
            positionMs = position,
            bufferedPositionMs = position,
            playbackSpeed = status.playbackRate.toFloat().takeIf { it > 0f } ?: 1f,
        )
    }

    private fun load(positionMs: Long, playWhenReady: Boolean) {
        val current = request ?: return
        val currentAttempt = attempt
        loadPositionMs = positionMs
        cancelSeek()
        intent.set(playWhenReady)
        mutableFailed.value = false
        loadSettled = false
        externalName = null
        appliedSubtitle = null
        subtitleTries = 0
        stalledSince = 0L
        isPlanning = false
        loadJob?.cancel()
        loadJob = scope.launch {
            mutablePreparing.value = true
            if (deliveries.isEmpty()) {
                isPlanning = true
                var planned = emptyList<Delivery>()
                try {
                    withContext(NonCancellable + Dispatchers.IO) { planned = planDeliveries(current) }
                    deliveries = planned
                    isPlanning = false
                } finally {
                    // An answer that nobody waits for any more still has to be closed.
                    if (deliveries !== planned) {
                        val unused = planned.firstNotNullOfOrNull { (it as? Delivery.Converted)?.converter }
                        if (unused != null) scope.launch(Dispatchers.IO) { unused.close() }
                    }
                }
            }
            val subtitle = subtitleUrl
            val start = loadPositionMs
            val delivery = deliveries[currentAttempt]
            val throughPhone = delivery !is Delivery.Direct
            val contentType = delivery.contentType
            val vtt = subtitle?.let { url -> withContext(Dispatchers.IO) { fetchWebVtt(url) } }
            val server = if (throughPhone || vtt != null) withContext(Dispatchers.IO) { relayServer() } else null
            if (throughPhone && server == null) return@launch fail("no local network address")
            server?.clear()
            usesRelay = throughPhone
            updateLocks()
            val videoUrl = when (delivery) {
                is Delivery.Direct -> current.sourceUrl
                is Delivery.Relayed -> server!!.addVideo(current.sourceUrl, current.headers, contentType)
                is Delivery.Converted -> {
                    val ready = withContext(Dispatchers.IO) {
                        runCatching { delivery.converter.prepare(start, delivery.format) }
                    }
                    ready.exceptionOrNull()?.let { error ->
                        CastLog.add("Conversion failed", error)
                        val reason = "conversion: ${error.message}"
                        if (error is UnsupportedMediaException) {
                            val next = delivery.converter.pastDamage(start)
                            return@launch if (next > start) load(next, intent.wantsPlaying) else onRejected(start, reason)
                        }
                        // The download is the problem, and no other format would help with that.
                        if (++downloadTries <= (if (hasPlayed) 3 else 1)) {
                            delay(2_000)
                            return@launch load(start, intent.wantsPlaying)
                        }
                        details += "\n$reason"
                        return@launch fail(reason, isDownload = true)
                    }
                    downloadTries = 0
                    loadAhead(delivery, start, maxWaitMs = 60_000)
                    delivery.converter.clearExternalSubtitles()
                    externalName = vtt?.let(delivery.converter::addExternalSubtitle)
                    server!!.addConverted(delivery.converter, delivery.format)
                }
            }
            val remote = client ?: return@launch
            val connected = session
            loadedUrl = videoUrl

            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                putString(MediaMetadata.KEY_TITLE, current.title)
                current.subtitle?.takeIf(String::isNotBlank)?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
                current.artworkUrl?.takeIf { it.startsWith("http") }?.let { addImage(WebImage(Uri.parse(it))) }
            }
            val media = MediaInfo.Builder(videoUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(contentType)
                .setMetadata(metadata)
                .setTextTrackStyle(subtitleStyle())
            if (delivery is Delivery.Converted) {
                val fragmented = delivery.format == "m4s"
                media.setHlsSegmentFormat(if (fragmented) HlsSegmentFormat.FMP4 else HlsSegmentFormat.TS)
                media.setHlsVideoSegmentFormat(if (fragmented) HlsVideoSegmentFormat.FMP4 else HlsVideoSegmentFormat.MPEG2_TS)
            }
            val load = MediaLoadRequestData.Builder()
                .setAutoplay(intent.wantsPlaying)
                .setCurrentTime(start.coerceAtLeast(0L))
            if (vtt != null && server != null && delivery !is Delivery.Converted) {
                media.setMediaTracks(
                    listOf(
                        MediaTrack.Builder(SubtitleTrackId, MediaTrack.TYPE_TEXT)
                            .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                            .setContentId(server.addSubtitle(vtt))
                            .setContentType("text/vtt")
                            .setName("Subtitles")
                            .setLanguage("en")
                            .build(),
                    ),
                )
                load.setActiveTrackIds(longArrayOf(SubtitleTrackId))
            }
            mutablePreparing.value = false
            CastLog.add("Loading attempt=$currentAttempt type=$contentType relay=$throughPhone subtitles=${vtt != null}")
            remote.load(load.setMediaInfo(media.build()).build()).setResultCallback { result ->
                if (request !== current || attempt != currentAttempt || subtitleUrl != subtitle) return@setResultCallback
                when {
                    result.status.isSuccess -> {
                        // Play or pause may have been pressed since the TV was told how to start.
                        if (!intent.wantsPlaying) remote.pause() else if (remote.isPaused) remote.play()
                        loadSettled = true
                        applySubtitle()
                    }
                    // Not an answer about the film: the TV is gone, and it is loaded again once it is back.
                    session !== connected || mutableReconnecting.value || mutableSleeping.value -> Unit
                    // Replaced by a newer load.
                    result.status.isCanceled || result.status.statusCode == ReplacedStatus -> Unit
                    else -> onRejected(start, "status ${result.status.statusCode}")
                }
            }
        }
    }

    private fun onRejected(positionMs: Long, reason: String) {
        if (request == null) return
        val name = when (val tried = deliveries.getOrNull(attempt)) {
            is Delivery.Converted -> "converted ${tried.format}"
            is Delivery.Relayed -> "through phone ${tried.contentType}"
            is Delivery.Direct -> "direct ${tried.contentType}"
            null -> "none"
        }
        details += "\n$name: $reason"
        if (attempt < deliveries.lastIndex) {
            CastLog.add("$name was refused: $reason")
            attempt++
            hasPlayed = false
            load(positionMs, intent.wantsPlaying)
        } else {
            fail(reason)
        }
    }

    /** Looks inside the file, since names are often wrong or missing. Ordered from most to least likely to play. */
    private fun planDeliveries(current: CastRequest): List<Delivery> {
        val named = castContentType(current.sourceUrl, current.streamType, current.filename)
        val phoneOnly = current.headers.isNotEmpty() || isPhoneOnlySource(current.sourceUrl)
        if (!canRelay(named)) return listOf(if (phoneOnly) Delivery.Relayed(named) else Delivery.Direct(named))
        val plain = buildList {
            if (!phoneOnly) add(Delivery.Direct(named))
            add(Delivery.Relayed("video/mp4"))
            if (named != "video/mp4") add(Delivery.Relayed(named))
        }
        val context = appContext ?: return plain
        return try {
            val source = byteSource(current.sourceUrl, current.headers)
            val head = ByteArray(4)
            source.open(0).use { input ->
                var read = 0
                while (read < head.size) read += input.read(head, read, head.size - read).takeIf { it > 0 } ?: break
            }
            if (MatroskaFile.isMatroska(head)) {
                val folder = File(context.cacheDir, "cast/${System.nanoTime()}")
                val converter = HlsConverter(source, folder, current.audioLanguages, CastAudioTranscoder::create)
                details = "MKV ${converter.description}"
                CastLog.add(details)
                buildList {
                    if (converter.canUseTs) add(Delivery.Converted(converter, "ts"))
                    add(Delivery.Converted(converter, "m4s"))
                    addAll(plain)
                }
            } else {
                details = "Not MKV (${head.joinToString("") { "%02x".format(it) }}), named $named"
                plain
            }
        } catch (error: Throwable) {
            CastLog.add("Could not look inside the file", error)
            details = "Could not convert: ${error.message}"
            plain
        }
    }

    private fun dropDeliveries() {
        val old = deliveries.filterIsInstance<Delivery.Converted>().map { it.converter }.distinct()
        deliveries = emptyList()
        // Closing waits for a running conversion, which must not hold up the screen.
        if (old.isNotEmpty()) scope.launch(Dispatchers.IO) { old.forEach(HlsConverter::close) }
    }

    private fun fail(reason: String, isDownload: Boolean = false) {
        mutableDownloadFailed.value = isDownload
        CastLog.add("The TV did not accept the stream: $reason")
        loadSettled = true
        mutablePreparing.value = false
        mutableFailed.value = true
        usesRelay = false
        updateLocks()
    }

    private fun onConnected(connected: CastSession) {
        session?.remoteMediaClient?.unregisterCallback(MediaCallback)
        session = connected
        connected.remoteMediaClient?.registerCallback(MediaCallback)
        watch()
        mutableConnection.value = CastConnection(true, connected.castDevice?.friendlyName)
        routeId = appContext?.let { MediaRouter.getInstance(it).selectedRoute.id }
        CastLog.add("Connected")
        if (reconnectJob != null || mutableSleeping.value) {
            reconnectJob?.cancel()
            reconnectJob = null
            mutableSleeping.value = false
            continueAfterDrop(connected)
        }
    }

    /** The TV may have played on from what it had; only load again when it stopped. */
    private fun continueAfterDrop(connected: CastSession) {
        fun finish() {
            if (session !== connected) return
            mutableReconnecting.value = false
            val state = client?.mediaStatus?.playerState ?: MediaStatus.PLAYER_STATE_IDLE
            // After a long pause the TV may be showing something from another phone.
            val isOurs = loadedUrl != null && client?.mediaInfo?.contentId == loadedUrl
            if (state == MediaStatus.PLAYER_STATE_IDLE || state == MediaStatus.PLAYER_STATE_UNKNOWN || !isOurs) {
                load(lastPositionMs, intent.wantsPlaying)
            } else {
                usesRelay = deliveries.getOrNull(attempt) !is Delivery.Direct
                updateLocks()
                if (intent.wantsPlaying && client?.isPaused == true) client?.play()
                loadSettled = true
            }
        }
        val remote = connected.remoteMediaClient ?: return finish()
        remote.requestStatus().setResultCallback { finish() }
    }

    private fun onEnded(error: Int) {
        if (reconnectJob != null) return
        if (error == CastStatusCodes.SUCCESS || request == null) return onDisconnected()
        // The player screen may be closed, so nobody else kept track lately.
        snapshot()
        // A jump that was under way is where to go on from.
        pendingSeekMs?.let { lastPositionMs = it }
        val next = afterDrop(intent.wantsPlaying, playerOpen) {
            // When it was the TV's app, someone may have chosen another one there, so do not insist for long.
            if (isConnectionTrouble(error)) recentDrops.allow(10) else recentClosings.allow(3)
        }
        CastLog.add("The TV dropped out: ${describe(error)}, $next. ${conditions()}")
        if (next == AfterDrop.Leave) return giveUp(error)
        session?.remoteMediaClient?.unregisterCallback(MediaCallback)
        session = null
        loadJob?.cancel()
        cancelSeek()
        loadSettled = false
        mutablePreparing.value = false
        if (next == AfterDrop.WaitForPlay) {
            intent.set(false)
            mutableSleeping.value = true
            // Nothing to serve until then, so the phone may rest.
            usesRelay = false
            updateLocks()
        } else {
            callBack(error, firstWaitMs = 1_500)
        }
    }

    private fun wake() {
        mutableSleeping.value = false
        loadSettled = false
        callBack(CastStatusCodes.TIMEOUT, firstWaitMs = 500)
    }

    private fun callBack(error: Int, firstWaitMs: Long) {
        mutableReconnecting.value = true
        reconnectJob = scope.launch(Dispatchers.Main) {
            val context = appContext ?: return@launch giveUp(error)
            val router = MediaRouter.getInstance(context)
            val selector = MediaRouteSelector.Builder().addControlCategory(
                CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID),
            ).build()
            val discovery = object : MediaRouter.Callback() {}
            router.addCallback(selector, discovery, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
            try {
                repeat(8) { round ->
                    delay(if (round == 0) firstWaitMs else 3_000)
                    router.routes.firstOrNull { it.id == routeId && it.isEnabled }?.let { route ->
                        CastLog.add("Calling the TV back")
                        router.selectRoute(route)
                        delay(9_000)
                    }
                }
            } finally {
                router.removeCallback(discovery)
            }
            giveUp(error)
        }
    }

    /** Everything around a dropout that could explain it. */
    private fun conditions(): String {
        val converted = deliveries.getOrNull(attempt) as? Delivery.Converted
        val ready = converted?.converter?.readyAheadMs(lastPositionMs, converted.format)
        return "At ${lastPositionMs / 1_000} s, ready ahead ${if (ready == Long.MAX_VALUE) "all" else ready?.div(1_000)} s, " +
            "holding $isHolding, jumping ${pendingSeekMs != null}, ${appContext?.let(::phoneState)}"
    }

    /** The TV or the Wi-Fi was out of reach for a moment, and nobody meant it. */
    private fun isConnectionTrouble(error: Int): Boolean {
        if (error in NetworkErrors) return true
        val reason = runCatching {
            appContext?.let { CastContext.getSharedInstance(it).getCastReasonCodeForCastStatusCode(error) }
        }.getOrNull()
        return reason in ConnectionReasons
    }

    private fun giveUp(error: Int) {
        CastLog.add("Gave up on the TV: ${describe(error)}")
        onDisconnected()
        appContext?.let { Toast.makeText(it, "The TV disconnected (${describe(error)})", Toast.LENGTH_LONG).show() }
    }

    /** The SDK's own numbers are undocumented; the reason they stand for is not. */
    private fun describe(error: Int): String {
        val reason = runCatching {
            appContext?.let { CastContext.getSharedInstance(it).getCastReasonCodeForCastStatusCode(error) }
        }.getOrNull()
        return if (reason == null) "code $error" else "code $error, reason $reason"
    }

    /** Playback that worked and then broke, usually on a slow download, goes on from the same place. */
    private fun onPlaybackBroke() {
        // Whatever went wrong during a pause is put right when play is pressed.
        if (hasPlayed && !intent.wantsPlaying) return
        if (!hasPlayed || !recentBreaks.allow(8)) {
            return onRejected(lastPositionMs, "playback error")
        }
        val place = pendingSeekMs ?: lastPositionMs
        val next = (deliveries.getOrNull(attempt) as? Delivery.Converted)?.converter?.pastDamage(place) ?: place
        CastLog.add("Playback broke at $place, going on at $next")
        loadSettled = false
        load(next, true)
    }

    /** Follows the TV also while no player is open, and gets it going again when it hangs. */
    private fun watch() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(2_000)
                snapshot()
                // Once a minute, to see afterwards what it was like before a dropout.
                if (++ticks % 30 == 0) CastLog.add(conditions())
                if (loadSettled) applySubtitle()
                (deliveries.getOrNull(attempt) as? Delivery.Converted)?.takeIf { loadSettled && !mutableFailed.value }
                    ?.let { it.converter.fill(it.format) }
                if (isStarving()) hold()
                if (isHanging()) {
                    val now = SystemClock.elapsedRealtime()
                    if (stalledSince == 0L) stalledSince = now
                    if (now - stalledSince > HangLimitMs) {
                        stalledSince = 0L
                        CastLog.add("The TV hangs with everything it needs")
                        onPlaybackBroke()
                    }
                } else {
                    stalledSince = 0L
                }
            }
        }
    }

    /** Waiting, because the download is behind. */
    private fun isStarving(): Boolean {
        val converted = (deliveries.getOrNull(attempt) as? Delivery.Converted)?.takeIf { loadSettled } ?: return false
        val remote = client ?: return false
        if (mutableFailed.value || !intent.wantsPlaying || pendingSeekMs != null || settling || isHolding) return false
        return remote.isBuffering && !converted.converter.isReady(remote.approximateStreamPosition, converted.format)
    }

    /** One longer wait instead of playing on for a few seconds and stopping again. */
    private fun hold() {
        val remote = client ?: return
        val delivery = deliveries.getOrNull(attempt) as? Delivery.Converted ?: return
        val position = remote.approximateStreamPosition.takeIf { it > 0L } ?: lastPositionMs
        CastLog.add("The download is behind at $position, loading ahead")
        isHolding = true
        remote.pause()
        holdJob = scope.launch {
            // Well below the time after which TVs close a paused film.
            loadAhead(delivery, position, maxWaitMs = 100_000)
            if (delivery.converter.isDownloadBroken) {
                // Loading anew finds out whether anything is left of the link, and says so if not.
                return@launch load(position, intent.wantsPlaying)
            }
            repeat(10) {
                if (!intent.wantsPlaying || remote.isPlaying) return@repeat
                if (remote.isPaused) remote.play()
                delay(1_500)
            }
            isHolding = false
        }
    }

    /**
     * Waits until the film can run for a while. A fast download needs little for that, a slow one gets
     * a minute's worth, and one that is too slow for the film starts after [maxWaitMs] all the same.
     */
    private suspend fun loadAhead(delivery: Delivery.Converted, positionMs: Long, maxWaitMs: Long) {
        val began = SystemClock.elapsedRealtime()
        val converter = delivery.converter
        val before = withContext(Dispatchers.IO) { converter.readyAheadMs(positionMs, delivery.format) }
        try {
            while (true) {
                val ready = withContext(Dispatchers.IO) { converter.readyAheadMs(positionMs, delivery.format) }
                val waited = SystemClock.elapsedRealtime() - began
                if (ready == Long.MAX_VALUE || converter.isDownloadBroken) return
                val gained = ready - before
                val isFast = waited >= 1_000 && gained >= waited * 2
                val wanted = if (isFast) FastHeadStartMs else SlowHeadStartMs
                if (ready >= wanted) return
                if (waited >= maxWaitMs) {
                    if (gained < waited) warnSlow()
                    return
                }
                // A moment's wait is not worth a message.
                if (waited > 1_500) mutableHeadStart.value = (ready * 100 / wanted).toInt().coerceIn(0, 99)
                converter.fill(delivery.format)
                delay(250)
            }
        } finally {
            mutableHeadStart.value = null
        }
    }

    private fun warnSlow() {
        if (hasWarnedSlow) return
        hasWarnedSlow = true
        appContext?.let {
            Toast.makeText(it, "This stream downloads slower than it plays. One with more seeders will stop less.", Toast.LENGTH_LONG).show()
        }
    }

    /** Waiting, although the phone has the next pieces ready. A slow download does not count. */
    private fun isHanging(): Boolean {
        val converted = (deliveries.getOrNull(attempt) as? Delivery.Converted)?.takeIf { loadSettled } ?: return false
        val remote = client ?: return false
        if (mutableFailed.value || !intent.wantsPlaying || pendingSeekMs != null || !remote.isBuffering) return false
        return converted.converter.isReady(remote.approximateStreamPosition, converted.format)
    }

    /** Counts events of the last ten minutes; false when there were already [limit]. */
    private fun ArrayDeque<Long>.allow(limit: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (isNotEmpty() && now - first() > 600_000) removeFirst()
        if (size >= limit) return false
        addLast(now)
        return true
    }

    private fun onDisconnected() {
        reconnectJob?.cancel()
        reconnectJob = null
        ticker?.cancel()
        ticker = null
        isPlanning = false
        cancelSeek()
        mutableReconnecting.value = false
        mutableSleeping.value = false
        loadedUrl = null
        session?.remoteMediaClient?.unregisterCallback(MediaCallback)
        session = null
        loadJob?.cancel()
        request = null
        subtitleUrl = null
        loadSettled = false
        mutableFailed.value = false
        mutablePreparing.value = false
        dropDeliveries()
        mutableConnection.value = CastConnection()
        stopRelay()
    }

    private object MediaCallback : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val remote = client ?: return
            val status = remote.mediaStatus ?: return
            intent.onTvState(
                isPlaying = status.playerState == MediaStatus.PLAYER_STATE_PLAYING,
                isPaused = status.playerState == MediaStatus.PLAYER_STATE_PAUSED,
                busy = !loadSettled || pendingSeekMs != null || settling || isHolding,
            )
            if (loadSettled) applySubtitle()
            if (!loadSettled || mutableFailed.value || status.playerState != MediaStatus.PLAYER_STATE_IDLE) return
            when (status.idleReason) {
                // A stream can load and then fail as soon as the TV tries to decode it.
                MediaStatus.IDLE_REASON_ERROR -> onPlaybackBroke()
                MediaStatus.IDLE_REASON_FINISHED -> {
                    // The TV closes itself some time after the end, and must not be called back for that.
                    intent.set(false)
                    usesRelay = false
                    updateLocks()
                }
            }
        }
    }

    private object SessionListener : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = onConnected(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = onConnected(session)
        override fun onSessionEnded(session: CastSession, error: Int) = onEnded(error)
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStartFailed(session: CastSession, error: Int) = onEnded(error)
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumeFailed(session: CastSession, error: Int) = onEnded(error)
        override fun onSessionSuspended(session: CastSession, reason: Int) = CastLog.add("Connection interrupted ($reason). ${conditions()}")
    }

    /** A server on the current Wi-Fi address; replaced when the phone changed networks. */
    private fun relayServer(): CastRelayServer? = synchronized(this) {
        val address = localNetworkAddress() ?: return null
        relay?.takeIf { it.host == address.hostAddress && it.isAlive }?.let { return it }
        relay?.close()
        relay = runCatching { CastRelayServer(address) }
            .onFailure { CastLog.add("Could not start the relay", it) }
            .getOrNull()
        relay
    }

    @Suppress("DEPRECATION")
    private fun localNetworkAddress(): InetAddress? {
        val manager = appContext?.getSystemService(ConnectivityManager::class.java) ?: return null
        // allNetworks, because a VPN hides Wi-Fi behind the active network.
        return manager.allNetworks.firstNotNullOfOrNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            val local = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!local || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
            manager.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        }
    }

    private fun stopRelay() {
        usesRelay = false
        updateLocks()
        synchronized(this) {
            relay?.close()
            relay = null
        }
    }

    /** The phone must stay reachable with its screen off for as long as it feeds the TV. */
    @Suppress("DEPRECATION")
    private fun updateLocks() {
        val context = appContext ?: return
        if (!usesRelay) {
            wakeLock?.takeIf { it.isHeld }?.release()
            wifiLock?.takeIf { it.isHeld }?.release()
            return
        }
        val wake = wakeLock ?: context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nuvio:cast")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        val wifi = wifiLock ?: context.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nuvio:cast")
            .apply { setReferenceCounted(false) }
            .also { wifiLock = it }
        runCatching {
            wake.acquire(6 * 60 * 60 * 1_000L)
            wifi.acquire()
        }.onFailure { CastLog.add("Could not keep the phone awake", it) }
    }

    /** White with a dark edge, readable on any picture without a box behind it. */
    private fun subtitleStyle() = TextTrackStyle().apply {
        foregroundColor = Color.WHITE
        backgroundColor = Color.TRANSPARENT
        edgeType = TextTrackStyle.EDGE_TYPE_OUTLINE
        edgeColor = Color.BLACK
    }

    private fun readSubtitle(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            out.write(buffer, 0, read)
            if (out.size() > 10 * 1024 * 1024) throw IOException("Too large for subtitles")
        }
    }

    private fun fetchWebVtt(url: String): String? = runCatching {
        localFile(url)?.let { return@runCatching subtitlesToWebVtt(it.inputStream().use(::readSubtitle)) }
        // Many subtitle links forward from http to https, which the plain connection would not follow.
        val connection = openFollowingRedirects(url, emptyMap(), null)
        try {
            if (connection.responseCode != 200) throw IOException("Status ${connection.responseCode}")
            subtitlesToWebVtt(connection.inputStream.use(::readSubtitle))
        } finally {
            connection.disconnect()
        }
    }.onFailure { CastLog.add("Could not read the subtitles", it) }.getOrNull()

    private const val ReplacedStatus = 2103
    private const val HangLimitMs = 45_000L
    private const val FastHeadStartMs = 20_000L
    private const val SlowHeadStartMs = 60_000L
    /** No track is called this, so that the wanted one counts as not yet chosen. */
    private const val Unapplied = "\u0000"
    private val ConnectionReasons = setOf(
        CastReasonCodes.SESSION_START_FAILED,
        CastReasonCodes.SESSION_RESUME_FAILED,
        CastReasonCodes.CAST_SOCKET_ERROR,
        CastReasonCodes.CAST_TIMEOUT,
        CastReasonCodes.NETWORK_ERROR,
    )
    private val NetworkErrors = setOf(
        CastStatusCodes.NETWORK_ERROR,
        CastStatusCodes.TIMEOUT,
        CastStatusCodes.INTERRUPTED,
        CastStatusCodes.DEVICE_CONNECTION_SUSPENDED,
    )
}
