package com.nuvio.app.features.viewingtime

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.watchprogress.ContinueWatchingItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FinishContinueWatchingTimeTest {
    private val minute = 60_000L
    private val movie = ContinueWatchingItem(
        parentMetaId = "film", parentMetaType = "movie", videoId = "film", title = "Film", subtitle = "",
        imageUrl = null, resumePositionMs = 20 * minute, durationMs = 60 * minute, progressFraction = 1f / 3f,
    )

    @Test
    fun resumed_row_uses_its_position_and_duration() {
        assertEquals(40 * minute, remainingContinueWatchingTimeMs(movie, MetaDetails("film", "movie", "Film", runtime = "120 min")))
    }

    @Test
    fun unwatched_movie_uses_already_loaded_metadata() {
        assertEquals(60 * minute, remainingContinueWatchingTimeMs(movie.copy(durationMs = 0, resumePositionMs = 0),
            MetaDetails("film", "movie", "Film", runtime = "60 min")))
    }

    @Test
    fun next_up_uses_the_next_episodes_runtime_and_not_the_seed_or_series_default() {
        val next = movie.copy(parentMetaId = "show", parentMetaType = "series", videoId = "show:1:2",
            seasonNumber = 1, episodeNumber = 2, isNextUp = true, durationMs = 0)
        val meta = MetaDetails("show", "series", "Show", runtime = "100 min", videos = listOf(
            MetaVideo("show:1:1", "First", season = 1, episode = 1, runtime = 100),
            MetaVideo("show:1:2", "Second", season = 1, episode = 2, runtime = 30),
        ))
        assertEquals(30 * minute, remainingContinueWatchingTimeMs(next, meta))
        assertNull(remainingContinueWatchingTimeMs(next, meta.copy(videos = meta.videos.take(1))))
    }

    @Test
    fun unknown_runtime_is_not_invented_from_percent_progress() {
        assertNull(remainingContinueWatchingTimeMs(movie.copy(durationMs = 0, resumeProgressFraction = 0.5f), null))
    }

    @Test
    fun explicit_resume_fraction_is_used_only_with_a_known_length() {
        assertEquals(30 * minute, remainingContinueWatchingTimeMs(movie.copy(resumePositionMs = 0, resumeProgressFraction = 0.5f), null))
        assertEquals(60 * minute, remainingContinueWatchingTimeMs(movie.copy(resumePositionMs = 0, resumeProgressFraction = Float.NaN), null))
    }
}
