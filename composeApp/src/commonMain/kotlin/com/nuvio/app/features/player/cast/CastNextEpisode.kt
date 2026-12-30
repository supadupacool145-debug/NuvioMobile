package com.nuvio.app.features.player.cast

import com.nuvio.app.features.streams.StreamItem

/** About the length of the credits: two minutes, or less for short episodes. */
private fun creditsMs(durationMs: Long): Long = minOf(120_000L, durationMs / 20)

/**
 * Whether the button for the next episode belongs on the phone while the TV plays. Used when the
 * credits are not marked in the episode's data, and earlier than the player's own prompt at the very end.
 */
internal fun isAtCastCredits(positionMs: Long, durationMs: Long, leadMs: Long = 0L): Boolean =
    durationMs >= 5 * 60_000L && positionMs > 0L && durationMs - positionMs <= creditsMs(durationMs) + leadMs

/**
 * What the TV plays best first, and nothing it cannot play. A release like the one just watched gets
 * a lead, so that picture and sound stay the same, but not over one that is clearly better.
 */
internal fun List<StreamItem>.bestForCast(watchedBingeGroup: String?): List<StreamItem> {
    val group = watchedBingeGroup?.trim().orEmpty()
    return mapNotNull { stream ->
        val score = castSuitability(stream) ?: return@mapNotNull null
        val isSameKind = group.isNotEmpty() && stream.behaviorHints.bingeGroup == group
        stream to if (isSameKind) score + 25 else score
    }.sortedByDescending { it.second }.map { it.first }
}
