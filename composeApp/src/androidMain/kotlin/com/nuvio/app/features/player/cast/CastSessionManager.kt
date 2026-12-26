package com.nuvio.app.features.player.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NuvioCast"
private const val SubtitleTrackId = 1L
private const val FallbackContentType = "video/mp4"

/** Owns the Cast session. Everything here runs on the main thread, as the Cast SDK requires. */
internal object CastSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableConnection = MutableStateFlow(CastConnection())
    val connection: StateFlow<CastConnection> = mutableConnection.asStateFlow()

    private val mutableFailed = MutableStateFlow(false)
    /** The TV refused the current stream in every way it was offered. */
    val failed: StateFlow<Boolean> = mutableFailed.asStateFlow()

    private var appContext: Context? = null
    private var session: CastSession? = null
    private var relay: CastRelayServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var loadJob: Job? = null
    private var request: CastRequest? = null
    private var subtitleUrl: String? = null
    private var attempt = 0
    private var loadSettled = false
    private var usesRelay = false
    private var lastPositionMs = 0L

    private val client: RemoteMediaClient? get() = session?.remoteMediaClient

    fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        // Fails on phones without Google Play services, where casting is simply unavailable.
        runCatching {
            CastContext.getSharedInstance(context.applicationContext, Executors.newSingleThreadExecutor())
                .addOnSuccessListener { castContext ->
                    castContext.sessionManager.addSessionManagerListener(SessionListener, CastSession::class.java)
                    castContext.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let(::onConnected)
                }
                .addOnFailureListener { Log.w(TAG, "Cast is unavailable", it) }
        }.onFailure { Log.w(TAG, "Cast is unavailable", it) }
    }

    fun play(next: CastRequest, subtitle: String?, playWhenReady: Boolean) {
        val sameStream = request?.let { it.sourceUrl == next.sourceUrl && it.headers == next.headers } == true
        val stillLoaded = client?.mediaStatus?.let { it.playerState != MediaStatus.PLAYER_STATE_IDLE } == true
        // Reopening the player on what the TV already plays takes control of it again.
        if (sameStream && stillLoaded && subtitle == subtitleUrl) return
        request = next
        subtitleUrl = subtitle
        attempt = 0
        lastPositionMs = next.startPositionMs
        load(next.startPositionMs, playWhenReady)
    }

    fun setSubtitle(url: String?) {
        if (url == subtitleUrl || request == null) return
        subtitleUrl = url
        val remote = client ?: return
        load(remote.approximateStreamPosition.takeIf { it > 0L } ?: lastPositionMs, !remote.isPaused)
    }

    fun resume() { client?.play() }

    fun pause() { client?.pause() }

    fun seekTo(positionMs: Long) {
        client?.seek(MediaSeekOptions.Builder().setPosition(positionMs.coerceAtLeast(0L)).build())
    }

    fun seekBy(offsetMs: Long) {
        val remote = client ?: return
        val end = remote.streamDuration.takeIf { it > 0L } ?: Long.MAX_VALUE
        seekTo((remote.approximateStreamPosition + offsetMs).coerceIn(0L, end))
    }

    fun setSpeed(speed: Float) { client?.setPlaybackRate(speed.coerceIn(0.5f, 2f).toDouble()) }

    /** Ends playback that cannot outlive the player screen, because the phone itself was the source. */
    fun onPlayerClosed() {
        if (!isPhoneOnlySource(request?.sourceUrl)) return
        loadJob?.cancel()
        client?.stop()
        request = null
        stopRelay()
    }

    fun snapshot(): PlayerPlaybackSnapshot {
        val remote = client
        val status = remote?.mediaStatus
        if (mutableFailed.value) return PlayerPlaybackSnapshot(isLoading = false)
        if (remote == null || status == null || !loadSettled) {
            return PlayerPlaybackSnapshot(positionMs = lastPositionMs)
        }
        val idle = status.playerState == MediaStatus.PLAYER_STATE_IDLE
        val ended = idle && status.idleReason == MediaStatus.IDLE_REASON_FINISHED
        val duration = remote.streamDuration.coerceAtLeast(0L)
        val position = if (ended && duration > 0L) duration else remote.approximateStreamPosition.coerceAtLeast(0L)
        if (!idle) lastPositionMs = position
        return PlayerPlaybackSnapshot(
            isLoading = remote.isBuffering || remote.isLoadingNextItem ||
                status.playerState == MediaStatus.PLAYER_STATE_LOADING,
            isPlaying = remote.isPlaying,
            isEnded = ended,
            durationMs = duration,
            positionMs = position,
            bufferedPositionMs = position,
            playbackSpeed = status.playbackRate.toFloat().takeIf { it > 0f } ?: 1f,
        )
    }

    private fun load(positionMs: Long, playWhenReady: Boolean) {
        val current = request ?: return
        val subtitle = subtitleUrl
        val currentAttempt = attempt
        mutableFailed.value = false
        loadSettled = false
        loadJob?.cancel()
        loadJob = scope.launch {
            // First as the stream is; then through the phone and labelled as MP4, which gets past
            // servers that send no usable type and receivers that refuse a type by name.
            val throughPhone = currentAttempt > 0 || current.headers.isNotEmpty() || isPhoneOnlySource(current.sourceUrl)
            val contentType = if (currentAttempt == 0) {
                castContentType(current.sourceUrl, current.streamType, current.filename)
            } else {
                FallbackContentType
            }
            val vtt = subtitle?.let { url -> withContext(Dispatchers.IO) { fetchWebVtt(url) } }
            val server = if (throughPhone || vtt != null) withContext(Dispatchers.IO) { relayServer() } else null
            if (throughPhone && server == null) return@launch fail("no local network address")
            server?.clear()
            usesRelay = throughPhone
            val videoUrl = if (throughPhone) {
                server!!.addVideo(current.sourceUrl, current.headers, contentType)
            } else {
                current.sourceUrl
            }
            updateLocks()
            val remote = client ?: return@launch

            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                putString(MediaMetadata.KEY_TITLE, current.title)
                current.subtitle?.takeIf(String::isNotBlank)?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
                current.artworkUrl?.takeIf { it.startsWith("http") }?.let { addImage(WebImage(Uri.parse(it))) }
            }
            val media = MediaInfo.Builder(videoUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(contentType)
                .setMetadata(metadata)
            val load = MediaLoadRequestData.Builder()
                .setAutoplay(playWhenReady)
                .setCurrentTime(positionMs.coerceAtLeast(0L))
            if (vtt != null && server != null) {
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
            Log.i(TAG, "Loading attempt=$currentAttempt type=$contentType relay=$throughPhone subtitles=${vtt != null}")
            remote.load(load.setMediaInfo(media.build()).build()).setResultCallback { result ->
                if (request !== current || attempt != currentAttempt || subtitleUrl != subtitle) return@setResultCallback
                when {
                    result.status.isSuccess -> loadSettled = true
                    // Replaced by a newer load.
                    result.status.isCanceled || result.status.statusCode == ReplacedStatus -> Unit
                    else -> onRejected(positionMs, playWhenReady, "status ${result.status.statusCode}")
                }
            }
        }
    }

    private fun onRejected(positionMs: Long, playWhenReady: Boolean, reason: String) {
        val current = request ?: return
        if (attempt == 0 && canRelay(castContentType(current.sourceUrl, current.streamType, current.filename))) {
            Log.i(TAG, "Trying again through the phone: $reason")
            attempt = 1
            load(positionMs, playWhenReady)
        } else {
            fail(reason)
        }
    }

    private fun fail(reason: String) {
        Log.w(TAG, "The TV did not accept the stream: $reason")
        loadSettled = true
        mutableFailed.value = true
    }

    private fun onConnected(connected: CastSession) {
        session?.remoteMediaClient?.unregisterCallback(MediaCallback)
        session = connected
        connected.remoteMediaClient?.registerCallback(MediaCallback)
        mutableConnection.value = CastConnection(true, connected.castDevice?.friendlyName)
    }

    private fun onDisconnected() {
        session?.remoteMediaClient?.unregisterCallback(MediaCallback)
        session = null
        loadJob?.cancel()
        request = null
        subtitleUrl = null
        loadSettled = false
        mutableFailed.value = false
        mutableConnection.value = CastConnection()
        stopRelay()
    }

    private object MediaCallback : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val status = client?.mediaStatus ?: return
            if (!loadSettled || mutableFailed.value || status.playerState != MediaStatus.PLAYER_STATE_IDLE) return
            when (status.idleReason) {
                // A stream can load and then fail as soon as the TV tries to decode it.
                MediaStatus.IDLE_REASON_ERROR -> onRejected(lastPositionMs, true, "playback error")
                MediaStatus.IDLE_REASON_FINISHED -> {
                    usesRelay = false
                    updateLocks()
                }
            }
        }
    }

    private object SessionListener : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = onConnected(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = onConnected(session)
        override fun onSessionEnded(session: CastSession, error: Int) = onDisconnected()
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStartFailed(session: CastSession, error: Int) = onDisconnected()
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumeFailed(session: CastSession, error: Int) = onDisconnected()
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    /** A server on the current Wi-Fi address; replaced when the phone changed networks. */
    private fun relayServer(): CastRelayServer? = synchronized(this) {
        val address = localNetworkAddress() ?: return null
        relay?.takeIf { it.host == address.hostAddress }?.let { return it }
        relay?.close()
        relay = runCatching { CastRelayServer(address) }
            .onFailure { Log.w(TAG, "Could not start the relay", it) }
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
        }.onFailure { Log.w(TAG, "Could not keep the phone awake", it) }
    }

    private fun fetchWebVtt(url: String): String? = runCatching {
        val connection = URL(url).openConnection()
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        try {
            subtitlesToWebVtt(connection.getInputStream().use { it.readBytes() })
        } finally {
            (connection as? HttpURLConnection)?.disconnect()
        }
    }.onFailure { Log.w(TAG, "Could not read the subtitles", it) }.getOrNull()

    private const val ReplacedStatus = 2103
}
