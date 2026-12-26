package com.nuvio.app.features.player.cast

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal actual object PlatformCast {
    actual val connection: StateFlow<CastConnection> = MutableStateFlow(CastConnection())
}

@Composable
internal actual fun PlatformCastButton(modifier: Modifier) = Unit

@Composable
internal actual fun CastPlayerSurface(
    request: CastRequest,
    subtitleUrl: String?,
    playWhenReady: Boolean,
    modifier: Modifier,
    onControllerReady: (PlayerEngineController) -> Unit,
    onSnapshot: (PlayerPlaybackSnapshot) -> Unit,
) = Unit
