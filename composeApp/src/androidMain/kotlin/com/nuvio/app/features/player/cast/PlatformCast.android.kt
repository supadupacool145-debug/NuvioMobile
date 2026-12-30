package com.nuvio.app.features.player.cast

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.flow.StateFlow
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

    LaunchedEffect(request.sourceUrl, request.headers) {
        CastSessionManager.play(request, subtitleUrl, playWhenReady)
        while (CastSessionManager.connection.value.connected) {
            // Repeated because the player drops its controller whenever it resets a source.
            latestOnControllerReady(controller)
            latestOnSnapshot(CastSessionManager.snapshot())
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
