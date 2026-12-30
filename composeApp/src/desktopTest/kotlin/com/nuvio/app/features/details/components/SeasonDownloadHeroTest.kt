package com.nuvio.app.features.details.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.input.key.Key
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_season_icon_name
import nuvio.composeapp.generated.resources.downloads_season_menu_download
import nuvio.composeapp.generated.resources.episodes_season
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The season download button in the hero action row, and how it follows the season strip. */
class SeasonDownloadHeroTest {
    @get:Rule
    val compose = createComposeRule()

    private val show = MetaDetails(
        id = "hero-download-test",
        type = "series",
        name = "Show",
        videos = listOf(
            MetaVideo(id = "hero-download-test:1:1", title = "One", released = "2020-01-01T00:00:00Z", season = 1, episode = 1),
            MetaVideo(id = "hero-download-test:2:1", title = "Two", released = "2020-02-01T00:00:00Z", season = 2, episode = 1),
        ),
    )

    private lateinit var selection: SeasonSelection

    private fun name(season: Int) = text(Res.string.downloads_season_icon_name, text(Res.string.episodes_season, season))

    /** The hero row and the season strip, wired the way the details page wires them. */
    private fun showPage(withStrip: Boolean = false) {
        compose.setContent {
            NuvioTheme {
                selection = rememberSeasonSelection(show.id)
                val season = selection.resolve(listOf(1, 2), default = null)
                Column {
                    DetailActionButtons(
                        actionsMenuLabel = "More actions",
                        secondaryActions = listOf(DetailSecondaryAction("Mark watched", Icons.Default.CheckCircle)),
                        isTablet = true,
                        trailingAction = seasonDownloadAction(show, season),
                    )
                    if (withStrip) DetailSeriesContent(meta = show, seasonSelection = selection)
                }
            }
        }
    }

    @Test
    fun the_button_sits_right_of_more_actions_with_the_same_size_and_is_named_for_the_season() {
        showPage()

        val more = compose.onNodeWithContentDescription("More actions").fetchSemanticsNode().boundsInRoot
        val download = compose.onNodeWithContentDescription(name(1))
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .fetchSemanticsNode().boundsInRoot
        assertTrue(download.left >= more.right, "download $download should be right of more actions $more")
        assertTrue(abs(download.center.y - more.center.y) < 1f)
        assertTrue(abs(download.height - more.height) < 1f)
        assertTrue(abs(download.width - more.width) < 1f)
    }

    @Test
    fun changing_the_selected_season_renames_the_button_at_once() {
        showPage()
        compose.onNodeWithContentDescription(name(1)).assertExists()

        compose.runOnIdle { selection.select(2) }

        compose.onNodeWithContentDescription(name(2)).assertExists()
        compose.onNodeWithContentDescription(name(1)).assertDoesNotExist()
    }

    @Test
    fun picking_a_season_in_the_strip_moves_the_hero_button_to_it() {
        showPage(withStrip = true)
        compose.onNodeWithContentDescription(name(1)).assertExists()

        compose.onNode(hasText(text(Res.string.episodes_season, 2)) and hasClickAction()).performClick()

        compose.onNodeWithContentDescription(name(2)).assertExists()
        assertEquals(2, selection.pickedSeason)
    }

    @Test
    fun clicking_opens_the_menu_whose_first_entry_downloads_the_selected_season() {
        showPage()
        compose.runOnIdle { selection.select(2) }

        compose.onNodeWithContentDescription(name(2)).performClick()

        compose.onNodeWithText(text(Res.string.downloads_season_menu_download, text(Res.string.episodes_season, 2))).assertIsDisplayed()
    }

    @Test
    fun the_button_is_reached_with_the_keyboard_and_enter_opens_the_menu() {
        showPage()

        compose.onNodeWithContentDescription(name(1)).requestFocus().performKeyInput { pressKey(Key.Enter) }

        compose.onNodeWithText(text(Res.string.downloads_season_menu_download, text(Res.string.episodes_season, 1))).assertIsDisplayed()
    }

    @Test
    fun a_movie_gets_no_season_button() {
        assertNull(seasonDownloadAction(show.copy(type = "movie"), 1))
        assertNull(seasonDownloadAction(show, null))
    }

    @Test
    fun the_selection_falls_back_to_the_default_then_the_first_season() {
        compose.setContent {
            NuvioTheme { selection = rememberSeasonSelection("fallback-test") }
        }
        compose.runOnIdle {
            assertEquals(2, selection.resolve(listOf(1, 2), default = 2))
            assertEquals(1, selection.resolve(listOf(1, 2), default = 7))
            selection.select(9)
            assertEquals(2, selection.resolve(listOf(1, 2), default = 2))
            selection.select(1)
            assertEquals(1, selection.resolve(listOf(1, 2), default = 2))
            assertNull(selection.resolve(emptyList(), default = 2))
        }
    }

    private fun text(resource: StringResource, vararg arguments: Any): String =
        runBlocking { getString(resource, *arguments) }
}
