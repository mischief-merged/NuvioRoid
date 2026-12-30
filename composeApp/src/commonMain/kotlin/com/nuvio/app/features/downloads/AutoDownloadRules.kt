package com.nuvio.app.features.downloads

import kotlinx.serialization.Serializable

/** Which episodes an automatic-download rule keeps downloaded. */
@Serializable
internal enum class AutoDownloadScope {
    /** The episodes that follow the last one watched. */
    NextUnwatched,

    /** The last released episodes in season and episode order, without the ones already watched. */
    LatestReleased,
}

/** Counts for a mixed rule. A zero count turns that part off. */
@Serializable
internal data class AutoDownloadMix(
    val nextUnwatched: Int = 0,
    val latestReleased: Int = 0,
    val randomRewatch: Int = 0,
) {
    fun normalized() = copy(
        nextUnwatched = nextUnwatched.coerceIn(0, 20),
        latestReleased = latestReleased.coerceIn(0, 20),
        randomRewatch = randomRewatch.coerceIn(0, 20),
    )
    val isEmpty: Boolean get() = nextUnwatched == 0 && latestReleased == 0 && randomRewatch == 0
}

/**
 * The automatic-download rule of one show. A show without a rule is never downloaded automatically.
 * The quality, bitrate and language are not part of the rule: they are the saved season-download
 * choices at the time episodes are queued.
 */
@Serializable
internal data class AutoDownloadRule(
    val parentMetaType: String,
    val parentMetaId: String,
    val title: String,
    val logo: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val keepCount: Int = DefaultKeepCount,
    val scope: AutoDownloadScope = AutoDownloadScope.NextUnwatched,
    /** Removes an episode this rule downloaded once it was watched to the end on this device. Off unless chosen. */
    val deleteAfterWatching: Boolean = false,
    /**
     * Episodes ("season|episode") that were seen in Downloads as a finished download this rule
     * queued, or that the user deleted from Downloads. One that is no longer there was removed, and
     * the rule does not fetch it again.
     */
    val ownedEpisodeKeys: Set<String> = emptySet(),
    /** Null preserves the original scope and count, including its watched-episode behavior. */
    val mix: AutoDownloadMix? = null,
    val randomEpisodeKeys: List<String> = emptyList(),
    /** Least recently picked first. Unpicked episodes get a turn before this list repeats. */
    val randomHistory: List<String> = emptyList(),
    /** Other episodes get a turn before retired episodes fill empty slots. */
    val randomRetiredKeys: Set<String> = emptySet(),
) {
    val key: String get() = autoDownloadRuleKey(parentMetaType, parentMetaId)

    fun normalized(): AutoDownloadRule =
        copy(keepCount = keepCount.takeIf { it in keepCountOptions } ?: DefaultKeepCount, mix = mix?.normalized())

    companion object {
        const val DefaultKeepCount = 3
        val keepCountOptions: List<Int> = listOf(1, 2, 3, 5, 7, 10)
    }
}

internal fun autoDownloadRuleKey(parentMetaType: String, parentMetaId: String): String =
    "${parentMetaType.trim().lowercase()}|${parentMetaId.trim()}"

/**
 * The show this download belongs to, in the same form as an automatic-download rule key, so a
 * show is named the same way whether it has a rule or not. Hand-started downloads carry it too.
 */
internal val DownloadItem.showKey: String
    get() = autoDownloadRuleKey(parentMetaType, parentMetaId)

internal fun autoDownloadEpisodeKey(seasonNumber: Int, episodeNumber: Int): String = "$seasonNumber|$episodeNumber"

/** What the last check of a rule found. Shown as text by the interface, never stored. */
internal enum class AutoDownloadStatus {
    NotChecked,
    Checking,
    UpToDate,

    /** Episodes are wanted and will be queued by the next check. */
    Pending,
    Downloading,
    Paused,

    /** The show's episode list could not be fetched. */
    CouldNotCheck,

    /** No source matched the saved choices. Tried again later. */
    NoSource,

    /** The only sources found were at this computer or a private network, which automatic downloads refuse. Tried again later. */
    PrivateSourcesSkipped,

    /** A download failed. Tried again later. */
    Failed,

    /** Adding episodes was stopped. Tried again later. */
    Stopped,

    /** The storage limit for automatic downloads is reached. */
    StorageLimitReached,

    /** The downloads volume has too little free space left for automatic downloads. */
    LowDiskSpace,

    /** The location that holds this show's downloads is not connected. Nothing is queued elsewhere. */
    FolderNotConnected,
}

internal data class AutoDownloadPlan(
    /** The episodes the rule wants downloaded right now, oldest first. */
    val window: List<SeasonBatchEpisode>,
    /** The part of [window] that has no download yet, or only a failed one. */
    val toDownload: List<SeasonBatchEpisode>,
)

/**
 * Decides which episodes [rule] wants. It reads nothing but its arguments.
 *
 * - Specials (season 0) are never downloaded automatically.
 * - Next unwatched: the episodes after the last watched one, [AutoDownloadRule.keepCount] of them.
 * - Latest released: the last [AutoDownloadRule.keepCount] released episodes in season and episode
 *   order, without the watched ones, so a show that was watched to the end gets nothing.
 * - A mix combines next unwatched, the newest released episodes (watched or not), and saved
 *   random picks. Overlap counts for every part and is queued once. Random selection is made and
 *   saved by the engine before this function is called.
 * - An episode the rule finished downloading before that is no longer in [downloads] was removed
 *   and is left out.
 * - An episode waiting for deletion after watching ([pendingRemovalDownloadIds]) counts as watched,
 *   so it does not take a slot in the keep-next window.
 * - An episode that is downloaded, downloading or paused, by the rule or by hand, counts as kept and
 *   is not queued again. One whose download failed, or whose finished file is too small to be the
 *   episode or is marked as not the real video, is queued again.
 */
internal fun planAutoDownload(
    rule: AutoDownloadRule,
    released: List<SeasonBatchEpisode>,
    isWatched: (SeasonBatchEpisode) -> Boolean,
    downloads: List<DownloadItem>,
    pendingRemovalDownloadIds: Set<String> = emptySet(),
): AutoDownloadPlan {
    val ordered = released
        .filter { it.seasonNumber > 0 }
        .distinctBy { it.autoDownloadKey }
        .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
    val statusByEpisode = downloads.episodeStatuses(rule.parentMetaId)
    val placeholders = downloads.placeholderEpisodeKeys(rule.parentMetaId, ordered)
    val pendingRemovalEpisodes = downloads.pendingRemovalEpisodeKeys(rule.parentMetaId, ordered, pendingRemovalDownloadIds)
    val treatedAsWatched: (SeasonBatchEpisode) -> Boolean = { episode ->
        episode.autoDownloadKey in pendingRemovalEpisodes || isWatched(episode)
    }
    val removed = rule.ownedEpisodeKeys - statusByEpisode.keys

    val mix = rule.mix
    val window = if (mix != null) {
        val next = ordered.drop(ordered.indexOfLast(treatedAsWatched) + 1)
            .filter { it.autoDownloadKey !in removed }.take(mix.nextUnwatched)
        val latest = ordered.takeLast(mix.latestReleased)
            .filter { it.autoDownloadKey !in removed && it.autoDownloadKey !in pendingRemovalEpisodes }
        val pickedKeys = rule.randomEpisodeKeys.take(mix.randomRewatch).toSet()
        val random = ordered.filter {
            it.autoDownloadKey in pickedKeys && it.autoDownloadKey !in removed && it.autoDownloadKey !in pendingRemovalEpisodes
        }
        (next + latest + random).distinctBy { it.autoDownloadKey }
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
    } else when (rule.scope) {
        AutoDownloadScope.NextUnwatched ->
            ordered
                .drop(ordered.indexOfLast(treatedAsWatched) + 1)
                .filter { it.autoDownloadKey !in removed }
                .take(rule.keepCount)
        AutoDownloadScope.LatestReleased ->
            ordered
                .takeLast(rule.keepCount)
                .filter { it.autoDownloadKey !in removed && !treatedAsWatched(it) }
    }
    val toDownload = window.filter { episode ->
        when (statusByEpisode[episode.autoDownloadKey]) {
            // A finished download that is only a placeholder clip is not the episode.
            DownloadStatus.Completed -> episode.autoDownloadKey in placeholders
            DownloadStatus.Downloading, DownloadStatus.Paused -> false
            DownloadStatus.Failed, null -> true
        }
    }
    return AutoDownloadPlan(window = window, toDownload = toDownload)
}

internal val SeasonBatchEpisode.autoDownloadKey: String
    get() = autoDownloadEpisodeKey(seasonNumber, episodeNumber)

/**
 * The episodes of [parentMetaId] that have a completed, real-video download waiting for deletion
 * after watching. Incomplete downloads and placeholders never count as watched.
 */
private fun List<DownloadItem>.pendingRemovalEpisodeKeys(
    parentMetaId: String,
    episodes: List<SeasonBatchEpisode>,
    pendingRemovalDownloadIds: Set<String>,
): Set<String> {
    if (pendingRemovalDownloadIds.isEmpty()) return emptySet()
    val parent = parentMetaId.trim()
    val runtimes = episodes.associate { it.autoDownloadKey to it.runtimeMinutes }
    return mapNotNullTo(mutableSetOf()) { item ->
        if (item.id !in pendingRemovalDownloadIds) return@mapNotNullTo null
        if (item.parentMetaId.trim() != parent) return@mapNotNullTo null
        if (item.status != DownloadStatus.Completed) return@mapNotNullTo null
        val season = item.seasonNumber ?: return@mapNotNullTo null
        val episode = item.episodeNumber ?: return@mapNotNullTo null
        val key = autoDownloadEpisodeKey(season, episode)
        if (item.isNotTheVideo(runtimes[key])) return@mapNotNullTo null
        key
    }
}

private fun DownloadItem.isNotTheVideo(runtimeMinutes: Int?): Boolean =
    isPlaceholder || finishedSizeBytes < minPlausibleVideoBytes(runtimeMinutes)

/**
 * The episodes of a show whose only finished download is not the video: marked as not the real
 * video, or too small to be one. An episode that also has a download that is not such a file, a good
 * copy or one that is on its way, is not in the set: the marked file is kept beside it, as a problem
 * for the user to deal with, and does not make the rule fetch again.
 */
internal fun List<DownloadItem>.placeholderEpisodeKeys(parentMetaId: String, episodes: List<SeasonBatchEpisode>): Set<String> {
    val parent = parentMetaId.trim()
    val runtimes = episodes.associate { it.autoDownloadKey to it.runtimeMinutes }
    val ofShow = mapNotNull { item ->
        val season = item.seasonNumber ?: return@mapNotNull null
        val episode = item.episodeNumber ?: return@mapNotNull null
        if (item.parentMetaId.trim() != parent) return@mapNotNull null
        autoDownloadEpisodeKey(season, episode) to item
    }
    return ofShow.groupBy({ it.first }, { it.second }).mapNotNullTo(mutableSetOf()) { (key, items) ->
        val finished = items.filter { it.status == DownloadStatus.Completed }
        val others = items.filter { it.status != DownloadStatus.Completed && it.status != DownloadStatus.Failed }
        key.takeIf {
            finished.isNotEmpty() && finished.all { it.isNotTheVideo(runtimes[key]) } && others.isEmpty()
        }
    }
}

/**
 * The status of each episode of a show. An episode with several downloads has the status of the one
 * that stands for it: one that is downloading or paused, else a finished one that is not marked,
 * else a marked or failed one.
 */
internal fun List<DownloadItem>.episodeStatuses(parentMetaId: String): Map<String, DownloadStatus> {
    val parent = parentMetaId.trim()
    fun rank(item: DownloadItem) = when {
        item.status == DownloadStatus.Downloading || item.status == DownloadStatus.Paused -> 0
        item.status == DownloadStatus.Completed && !item.isPlaceholder -> 1
        else -> 2
    }
    return mapNotNull { item ->
        val season = item.seasonNumber ?: return@mapNotNull null
        val episode = item.episodeNumber ?: return@mapNotNull null
        if (item.parentMetaId.trim() != parent) return@mapNotNull null
        autoDownloadEpisodeKey(season, episode) to item
    }.groupBy({ it.first }, { it.second }).mapValues { (_, items) -> items.minBy(::rank).status }
}

/** How long a rule waits before it tries an episode again: 1 hour, 3 hours, 12 hours, then daily. */
internal fun autoDownloadRetryDelayMs(failedAttempts: Int): Long {
    val hour = 3_600_000L
    return when {
        failedAttempts <= 1 -> hour
        failedAttempts == 2 -> 3 * hour
        failedAttempts == 3 -> 12 * hour
        else -> 24 * hour
    }
}
