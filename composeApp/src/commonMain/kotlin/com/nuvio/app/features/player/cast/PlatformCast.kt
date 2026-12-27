package com.nuvio.app.features.player.cast

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import kotlinx.coroutines.flow.StateFlow

/** The connected Google Cast device; [connected] is false while playback stays on this device. */
internal data class CastConnection(
    val connected: Boolean = false,
    val deviceName: String? = null,
)

internal expect object PlatformCast {
    val connection: StateFlow<CastConnection>
}

/** What the TV is asked to play. */
internal data class CastRequest(
    val sourceUrl: String,
    val headers: Map<String, String>,
    val streamType: String?,
    val filename: String?,
    val title: String,
    val subtitle: String?,
    val artworkUrl: String?,
    val startPositionMs: Long,
    /** Preferred sound languages, best first. */
    val audioLanguages: List<String> = emptyList(),
)

/** Google Cast device picker. Draws nothing where casting is not supported. */
@Composable
internal expect fun PlatformCastButton(modifier: Modifier = Modifier)

/** Takes the place of the local player while a Cast device is connected. */
@Composable
internal expect fun CastPlayerSurface(
    request: CastRequest,
    subtitleUrl: String?,
    playWhenReady: Boolean,
    modifier: Modifier,
    onControllerReady: (PlayerEngineController) -> Unit,
    onSnapshot: (PlayerPlaybackSnapshot) -> Unit,
)
