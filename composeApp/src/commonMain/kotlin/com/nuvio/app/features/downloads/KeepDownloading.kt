package com.nuvio.app.features.downloads

import com.nuvio.app.core.time.EpisodeReleaseDatePlatform
import com.nuvio.app.features.details.EpisodeAvailability
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.availability

/**
 * A show is still airing when its details list an episode dated in the future, or when its status
 * says it is continuing. "Continuing" (catalog) and "Returning Series" (metadata) both count.
 * Ended, canceled and cancelled do not, even when another word is present. A status such as
 * "In Production" does not by itself: only a future episode does. An episode that is unavailable
 * with a past or missing date is not an unreleased episode.
 */
internal fun MetaDetails.isStillAiring(nowEpochMs: Long = EpisodeReleaseDatePlatform.nowEpochMs()): Boolean {
    if (statusSaysContinuing(status)) return true
    return videos.any { it.availability(nowEpochMs) == EpisodeAvailability.NotReleased }
}

internal fun statusSaysContinuing(status: String?): Boolean {
    val text = status?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    if ("ended" in text || "canceled" in text || "cancelled" in text) return false
    return "continuing" in text || "returning" in text
}

/** The automatic-download rule for "keep downloading new episodes": the latest released part, at the usual count. */
internal val KeepDownloadingLatestReleased =
    AutoDownloadMix(latestReleased = AutoDownloadRule.DefaultKeepCount)

/** The season-download step asks only for a show that is still airing, has no rule, and has not already been told no. */
internal fun shouldOfferKeepDownloading(stillAiring: Boolean, hasRule: Boolean, declined: Boolean): Boolean =
    stillAiring && !hasRule && !declined

/**
 * The show page says new episodes are not downloaded automatically when the show is still airing,
 * has a download, and has no rule. Saying no in the season-download step does not hide this line:
 * Turn on is how that choice is changed later.
 */
internal fun shouldShowNewEpisodesHint(stillAiring: Boolean, hasDownloads: Boolean, hasRule: Boolean): Boolean =
    stillAiring && hasDownloads && !hasRule

/** A failed download is not one the show has. Anything still queued, paused or finished is. */
internal fun showHasDownloads(items: List<DownloadItem>, parentMetaId: String): Boolean {
    val parent = parentMetaId.trim()
    if (parent.isEmpty()) return false
    return items.any { item -> item.parentMetaId.trim() == parent && item.status != DownloadStatus.Failed }
}
