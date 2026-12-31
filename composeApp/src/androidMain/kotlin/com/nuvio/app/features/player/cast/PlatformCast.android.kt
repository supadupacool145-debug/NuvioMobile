package com.nuvio.app.features.player.cast

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.view.ContextThemeWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import com.nuvio.app.features.player.AudioTrack
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.SubtitleTrack
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.cast_download_failed
import nuvio.composeapp.generated.resources.cast_loading_ahead
import nuvio.composeapp.generated.resources.cast_playing_on
import nuvio.composeapp.generated.resources.cast_preparing
import nuvio.composeapp.generated.resources.cast_reconnecting
import nuvio.composeapp.generated.resources.cast_sleeping
import nuvio.composeapp.generated.resources.cast_unsupported_stream
import nuvio.composeapp.generated.resources.cast_your_tv
import org.jetbrains.compose.resources.stringResource

internal actual object PlatformCast {
    actual val connection: StateFlow<CastConnection> get() = CastSessionManager.connection
}

@Composable
internal actual fun PlatformCastButton(modifier: Modifier) {
    AndroidView(
        modifier = modifier.size(48.dp),
        factory = { context ->
            // A fixed dark theme, so the icon is white over the video in light mode too.
            val themed = ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat_NoActionBar)
            MediaRouteButton(themed).also { button ->
                runCatching { CastButtonFactory.setUpMediaRouteButton(context.applicationContext, button) }
                // Holding the button shares what happened lately, to find out why a TV dropped out.
                button.setOnLongClickListener {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, CastLog.recent())
                    runCatching {
                        context.startActivity(Intent.createChooser(share, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.isSuccess
                }
            }
        },
    )
}

@Composable
internal actual fun CastPlayerSurface(
    request: CastRequest,
    subtitleUrl: String?,
    playWhenReady: Boolean,
    modifier: Modifier,
    onControllerReady: (PlayerEngineController) -> Unit,
    onSnapshot: (PlayerPlaybackSnapshot) -> Unit,
) {
    val connection by CastSessionManager.connection.collectAsStateWithLifecycle()
    val failed by CastSessionManager.failed.collectAsStateWithLifecycle()
    val downloadFailed by CastSessionManager.downloadFailed.collectAsStateWithLifecycle()
    val reconnecting by CastSessionManager.reconnecting.collectAsStateWithLifecycle()
    val sleeping by CastSessionManager.sleeping.collectAsStateWithLifecycle()
    val preparing by CastSessionManager.preparing.collectAsStateWithLifecycle()
    val headStart by CastSessionManager.headStart.collectAsStateWithLifecycle()
    val latestOnControllerReady by rememberUpdatedState(onControllerReady)
    val latestOnSnapshot by rememberUpdatedState(onSnapshot)
    val controller = remember { CastPlayerController() }
    var isRunning by remember { mutableStateOf(false) }
    // With the screen off, Android slows the Wi-Fi down, and the TV loses the phone.
    KeepScreenAwake(isRunning && !sleeping && !failed)

    LaunchedEffect(request.sourceUrl, request.headers) {
        CastSessionManager.play(request, subtitleUrl, playWhenReady)
        while (CastSessionManager.connection.value.connected) {
            // Repeated because the player drops its controller whenever it resets a source.
            latestOnControllerReady(controller)
            val snapshot = CastSessionManager.snapshot()
            isRunning = snapshot.isPlaying || snapshot.isLoading
            latestOnSnapshot(snapshot)
            delay(500)
        }
    }
    LaunchedEffect(subtitleUrl) { CastSessionManager.setSubtitle(subtitleUrl) }
    DisposableEffect(Unit) {
        onDispose { CastSessionManager.onPlayerClosed() }
    }

    Box(modifier.background(Color.Black), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.fillMaxWidth(0.7f).fillMaxHeight(0.45f).padding(top = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(
                    Res.string.cast_playing_on,
                    connection.deviceName ?: stringResource(Res.string.cast_your_tv),
                ),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            if (preparing || reconnecting || sleeping || headStart != null) {
                val percent = headStart
                Text(
                    text = if (percent != null) stringResource(Res.string.cast_loading_ahead, percent) else stringResource(
                        when {
                            sleeping -> Res.string.cast_sleeping
                            reconnecting -> Res.string.cast_reconnecting
                            else -> Res.string.cast_preparing
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center,
                )
            }
            if (failed) {
                Text(
                    text = stringResource(
                        if (downloadFailed) Res.string.cast_download_failed else Res.string.cast_unsupported_stream,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = CastSessionManager.details,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.5f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** On, but dark after a minute without a touch, to spare the battery. */
@Composable
private fun KeepScreenAwake(isAwake: Boolean) {
    val view = LocalView.current
    val lastTouch by CastScreen.lastTouch.collectAsStateWithLifecycle()
    DisposableEffect(view, isAwake) {
        view.keepScreenOn = isAwake
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(view, isAwake, lastTouch) {
        val window = view.context.findActivity()?.window
        var before: Float? = null
        val dim = Runnable {
            window?.attributes = window?.attributes?.apply {
                before = screenBrightness
                screenBrightness = 0.01f
            }
        }
        if (isAwake) view.postDelayed(dim, 60_000)
        onDispose {
            view.removeCallbacks(dim)
            before?.let { value -> window?.attributes = window?.attributes?.apply { screenBrightness = value } }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Told by the activity, as touches do not reach the casting screen below the controls. */
object CastScreen {
    private val mutableLastTouch = MutableStateFlow(0L)
    val lastTouch: StateFlow<Long> = mutableLastTouch.asStateFlow()

    fun onTouch() {
        val now = SystemClock.elapsedRealtime()
        if (now - mutableLastTouch.value > 500) mutableLastTouch.value = now
    }
}

private class CastPlayerController : PlayerEngineController {
    override fun play() = CastSessionManager.resume()
    override fun pause() = CastSessionManager.pause()
    override fun seekTo(positionMs: Long) = CastSessionManager.seekTo(positionMs)
    override fun seekBy(offsetMs: Long) = CastSessionManager.seekBy(offsetMs)
    override fun retry() = CastSessionManager.resume()
    override fun setPlaybackSpeed(speed: Float) = CastSessionManager.setSpeed(speed)

    // The converter picks the sound track, best language first. Addon subtitles reach the TV through
    // the subtitleUrl of CastPlayerSurface.
    override fun getAudioTracks(): List<AudioTrack> = emptyList()
    override fun getSubtitleTracks(): List<SubtitleTrack> = CastSessionManager.subtitleTracks()
    override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
    override fun selectAudioTrack(index: Int) = Unit
    override fun selectSubtitleTrack(index: Int) = CastSessionManager.selectSubtitleTrack(index)
    override fun setSubtitleUri(url: String) = Unit
    override fun clearExternalSubtitle() = Unit
    override fun clearExternalSubtitleAndSelect(trackIndex: Int) = CastSessionManager.selectSubtitleTrack(trackIndex)
}
