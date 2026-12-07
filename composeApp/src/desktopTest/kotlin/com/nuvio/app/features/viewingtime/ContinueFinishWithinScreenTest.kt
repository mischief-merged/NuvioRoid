package com.nuvio.app.features.viewingtime

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.home.components.HomeContinueWatchingSection
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchprogress.ContinueWatchingItem
import com.nuvio.app.features.watchprogress.ContinueWatchingSectionStyle
import org.junit.Rule
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ContinueFinishWithinScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun card_shelf_filters_and_marks_unknown_lengths() = checkShelf(ContinueWatchingSectionStyle.Card)

    @Test
    fun wide_shelf_filters_and_marks_unknown_lengths() = checkShelf(ContinueWatchingSectionStyle.Wide)

    @Test
    fun poster_shelf_filters_and_marks_unknown_lengths() = checkShelf(ContinueWatchingSectionStyle.Poster)

    @Test
    fun one_chip_controls_both_continue_watching_and_upcoming() {
        val selected = mutableStateOf<Int?>(null)
        compose.setContent {
            NuvioTheme {
                Column {
                    HomeContinueWatchingSection(
                        items = listOf(row("Fits now", 30, 0)), style = ContinueWatchingSectionStyle.Card,
                        dataSourceKey = WatchProgressSource.NUVIO_SYNC,
                        finishMinutes = selected.value, onFinishMinutesSelected = { selected.value = it },
                    )
                    HomeContinueWatchingSection(
                        items = listOf(row("Long upcoming", 121, 0)), style = ContinueWatchingSectionStyle.Card,
                        dataSourceKey = WatchProgressSource.NUVIO_SYNC, title = "Upcoming", showFinishWithin = false,
                        finishMinutes = selected.value, onFinishMinutesSelected = { selected.value = it },
                    )
                }
            }
        }
        compose.onAllNodesWithText("Finish within").assertCountEquals(1)
        compose.onNodeWithText("Finish within").performClick()
        compose.onNodeWithText("30 minutes").performClick()
        compose.onNodeWithText("Fits now").assertExists()
        compose.onAllNodesWithText("Long upcoming").assertCountEquals(0)
        compose.onAllNodesWithText("Finish within: 30 minutes").assertCountEquals(1)
    }

    private fun checkShelf(style: ContinueWatchingSectionStyle) {
        compose.setContent {
            NuvioTheme {
                HomeContinueWatchingSection(
                    items = listOf(row("Unknown", 0, 0), row("Fits", 60, 30), row("Too long", 121, 0)),
                    style = style,
                    dataSourceKey = WatchProgressSource.NUVIO_SYNC,
                    onItemClick = {},
                )
            }
        }
        compose.onNodeWithText("Finish within").performClick()
        compose.onNodeWithText("30 minutes").performClick()
        compose.onNodeWithText("Fits").assertExists()
        compose.onAllNodesWithText("Too long").assertCountEquals(0)
        compose.onNodeWithText("Length unknown").assertExists()
        compose.onNodeWithText("30m left").assertExists()
        compose.onNodeWithText("Finish within: 30 minutes").performClick()
        compose.onNodeWithText("Off").performClick()
        compose.onAllNodesWithText("Length unknown").assertCountEquals(0)
    }

    private fun row(title: String, duration: Int, position: Int) = ContinueWatchingItem(
        parentMetaId = title, parentMetaType = "movie", videoId = title, title = title, subtitle = "",
        imageUrl = null, resumePositionMs = position * 60_000L, durationMs = duration * 60_000L,
        progressFraction = if (duration > 0) position.toFloat() / duration else 0f,
    )
}
