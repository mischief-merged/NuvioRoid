package com.nuvio.app.features.viewingtime

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.runtimeMinutesFor
import com.nuvio.app.features.watchprogress.ContinueWatchingItem

internal fun remainingContinueWatchingTimeMs(item: ContinueWatchingItem, metadata: MetaDetails?): Long? {
    val metadataMs = metadata?.runtimeMinutesFor(item.videoId, item.seasonNumber, item.episodeNumber)?.times(60_000L)
    val duration = preferredWatchDurationMs(null, item.durationMs.takeIf { it > 0L }, metadataMs)
    // Next-up rows refer to the next episode, never the seed episode's position or length.
    val position = when {
        item.isNextUp -> 0L
        item.resumePositionMs > 0L -> item.resumePositionMs
        else -> item.resumeProgressFraction?.takeIf { it.isFinite() && it in 0f..1f }
            ?.let { fraction -> duration?.let { (it * fraction.toDouble()).toLong() } } ?: 0L
    }
    return remainingWatchTimeMs(duration, position)
}
