package com.nuvio.app.features.player.cast

/**
 * Whether the person wants the film to run. The TV also pauses for a jump or when it drops out,
 * and that must never be taken for someone pressing pause, nor the other way round.
 */
internal class CastPlayIntent {
    var wantsPlaying = true
        private set

    fun set(playing: Boolean) {
        wantsPlaying = playing
    }

    /** [busy] while the TV is loading, jumping or gone, when its state says nothing about the person. */
    fun onTvState(isPlaying: Boolean, isPaused: Boolean, busy: Boolean) {
        if (busy) return
        // Someone may have used the TV remote or the phone's notification.
        if (isPlaying) wantsPlaying = true else if (isPaused) wantsPlaying = false
    }
}

internal enum class AfterDrop { Leave, Reconnect, WaitForPlay }

/** What to do when the TV ended the session by itself. */
internal fun afterDrop(wantsPlaying: Boolean, playerOpen: Boolean, mayReconnect: () -> Boolean): AfterDrop = when {
    // TVs close the cast app during a longer pause. Calling them back would only wake them again and again.
    !wantsPlaying -> if (playerOpen) AfterDrop.WaitForPlay else AfterDrop.Leave
    mayReconnect() -> AfterDrop.Reconnect
    else -> if (playerOpen) AfterDrop.WaitForPlay else AfterDrop.Leave
}
