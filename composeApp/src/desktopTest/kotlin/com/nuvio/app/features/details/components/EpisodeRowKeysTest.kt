package com.nuvio.app.features.details.components

import com.nuvio.app.features.details.MetaVideo
import kotlin.test.*

class EpisodeRowKeysTest {
    @Test
    fun inserting_an_episode_keeps_existing_keys() {
        val episodes = listOf(MetaVideo("two", "Two", season = 1, episode = 2),
            MetaVideo("three", "Three", season = 1, episode = 3))
        assertEquals(episodeRowKeys(episodes), episodeRowKeys(listOf(
            MetaVideo("one", "One", season = 1, episode = 1)) + episodes).drop(1))
    }

    @Test
    fun specials_duplicate_numbers_and_duplicate_records_have_unique_keys() {
        val special = MetaVideo("", "Special", season = 0, episode = 0)
        val episodes = listOf(special, special.copy(title = "Other"), special,
            special.copy(id = "special"), special.copy(season = null, episode = null))
        val keys = episodeRowKeys(episodes)
        assertEquals(episodes.size, keys.toSet().size)
        assertEquals(keys, episodeRowKeys(listOf(MetaVideo("new", "New")) + episodes).drop(1))
    }
}
