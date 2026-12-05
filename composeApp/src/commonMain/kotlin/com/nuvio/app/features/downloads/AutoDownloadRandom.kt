package com.nuvio.app.features.downloads

import kotlin.random.Random

/** Seedable selection, kept outside the download planner. */
internal fun randomEpisodePicker(random: Random): (List<String>) -> String = { keys -> keys[random.nextInt(keys.size)] }

internal fun AutoDownloadRule.retireRandom(keys: Set<String>): AutoDownloadRule {
    val retired = randomEpisodeKeys.filter { it in keys }.toSet()
    if (retired.isEmpty()) return this
    return copy(
        randomEpisodeKeys = randomEpisodeKeys.filterNot { it in retired },
        randomRetiredKeys = randomRetiredKeys + retired,
    )
}

/** Keeps existing picks, then fills missing slots in turn order with a random choice of new episodes. */
internal fun refillRandomEpisodes(
    rule: AutoDownloadRule,
    released: List<SeasonBatchEpisode>,
    isWatched: (SeasonBatchEpisode) -> Boolean,
    downloads: List<DownloadItem>,
    pendingRemovalDownloadIds: Set<String> = emptySet(),
    pick: (List<String>) -> String,
): AutoDownloadRule {
    val count = rule.mix?.randomRewatch ?: return rule
    val pool = released.filter { it.seasonNumber > 0 && isWatched(it) }
        .map { it.autoDownloadKey }.distinct().sorted()
    val present = downloads.episodeStatuses(rule.parentMetaId).keys
    val pending = downloads.filter { it.parentMetaId.trim() == rule.parentMetaId.trim() && it.id in pendingRemovalDownloadIds }
        .mapNotNull { item ->
            val season = item.seasonNumber ?: return@mapNotNull null
            val episode = item.episodeNumber ?: return@mapNotNull null
            autoDownloadEpisodeKey(season, episode)
        }.toSet()
    val missing = rule.randomEpisodeKeys.filter {
        it !in pool || it in pending || (it in rule.ownedEpisodeKeys && it !in present)
    }.toSet()
    val current = rule.retireRandom(missing)
    val selected = current.randomEpisodeKeys.distinct().take(count).toMutableList()
    val history = current.randomHistory.filter { it in pool }.distinct().toMutableList()
    // Older payloads can contain picks without history; those picks have already had a turn.
    selected.filterNot { it in history }.forEach(history::add)
    var blocked = current.randomRetiredKeys
    while (selected.size < count) {
        val available = pool.filter { it !in selected && it !in pending }
        // Once the other episodes have had a turn, retired episodes can fill the remaining slots.
        val candidates = available.filterNot { it in blocked }.ifEmpty {
            blocked = emptySet()
            available
        }
        if (candidates.isEmpty()) break
        val fresh = candidates.filterNot { it in history }
        val chosen = if (fresh.isNotEmpty()) pick(fresh).also { require(it in fresh) }
            else history.first { it in candidates }
        selected += chosen
        history.remove(chosen)
        history += chosen
    }
    return current.copy(
        randomEpisodeKeys = selected,
        randomHistory = history,
        randomRetiredKeys = blocked,
        // A new turn may fetch an episode that an earlier turn had and removed.
        ownedEpisodeKeys = current.ownedEpisodeKeys - (selected.toSet() - current.randomEpisodeKeys.toSet()),
    )
}
