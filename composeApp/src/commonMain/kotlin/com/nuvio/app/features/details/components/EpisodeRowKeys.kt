package com.nuvio.app.features.details.components

import com.nuvio.app.features.details.MetaVideo

/** Occurrences count only identical identities, so an unrelated insertion never renumbers a card. */
internal fun episodeRowKeys(episodes: List<MetaVideo>): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return episodes.map { episode ->
        // Length prefixes keep ids containing punctuation from colliding with the suffix.
        val identity = "${episode.season}:${episode.episode}:" +
            listOf(episode.id, episode.title, episode.released.orEmpty()).joinToString(":") { "${it.length}:$it" }
        val occurrence = occurrences[identity] ?: 0
        occurrences[identity] = occurrence + 1
        "$identity#$occurrence"
    }
}
