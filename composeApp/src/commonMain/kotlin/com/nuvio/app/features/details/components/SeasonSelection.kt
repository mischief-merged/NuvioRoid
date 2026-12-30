package com.nuvio.app.features.details.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable

/**
 * The season picked on a series page. The season strip writes it and the hero's download button
 * reads it, so both always act on the same season.
 */
@Stable
class SeasonSelection internal constructor(private val picked: MutableState<Int?>) {
    /** The season the user picked, or null before any pick. */
    val pickedSeason: Int? get() = picked.value

    fun select(season: Int) {
        picked.value = season
    }

    /**
     * The picked season when the show has it, otherwise [default] when the show has that, otherwise
     * the first of [seasons] in their display order. Null when there are no seasons.
     */
    fun resolve(seasons: List<Int>, default: Int?): Int? =
        pickedSeason?.takeIf { it in seasons }
            ?: default?.takeIf { it in seasons }
            ?: seasons.firstOrNull()
}

/** Kept per title, and across configuration changes, like the strip's own choice was. */
@Composable
fun rememberSeasonSelection(metaId: String): SeasonSelection {
    val picked = rememberSaveable(metaId) { mutableStateOf<Int?>(null) }
    return remember(picked) { SeasonSelection(picked) }
}
