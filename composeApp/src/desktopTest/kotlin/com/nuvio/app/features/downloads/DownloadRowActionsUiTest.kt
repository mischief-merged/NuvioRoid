package com.nuvio.app.features.downloads

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.NuvioToastController
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_download_now_description
import nuvio.composeapp.generated.resources.downloads_pause_count
import nuvio.composeapp.generated.resources.downloads_pause_description
import nuvio.composeapp.generated.resources.downloads_resume_description
import nuvio.composeapp.generated.resources.downloads_resume_paused_count
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The button of each row names what it does, and the group's buttons say how many rows they take. */
@OptIn(ExperimentalTestApi::class)
class DownloadRowActionsUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val backend = DownloadsScreenTest.FakeBackend()
    private val realBackend = DownloadsRepository.backend
    private val realHold = DownloadsRepository.connectionHold
    private val connection = ConnectionHold()

    @Before
    fun use_an_in_memory_store() {
        NuvioToastController.dismiss()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
        DownloadsRepository.connectionHold = connection
    }

    @After
    fun restore_the_real_repository() {
        NuvioToastController.dismiss()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
        DownloadsRepository.connectionHold = realHold
    }

    private fun text(resource: StringResource, vararg arguments: Any) = runBlocking { getString(resource, *arguments) }

    private fun stored(id: String, status: String, episode: Int, extra: String = ""): String =
        """{"id":"$id","contentType":"series","parentMetaType":"series","seasonNumber":2,"episodeNumber":$episode,""" +
            """"videoId":"tt1:2:$episode","parentMetaId":"tt1","title":"Pantheon","streamTitle":"1080p","providerName":"Addon",""" +
            """"sourceUrl":"https://example.com/$id.mkv","fileName":"$id.mkv","status":"$status",""" +
            """"downloadedBytes":10,"totalBytes":100,"createdAtEpochMs":$episode,"updatedAtEpochMs":${System.currentTimeMillis()}$extra}"""

    private fun travelHeld(id: String, episode: Int) =
        stored(id, "Paused", episode, ""","pausedByConnection":true,"autoDownloadRuleKey":"rule"""")

    private fun show(vararg items: String) {
        backend.payload = """{"items":[${items.joinToString(",")}]}"""
        compose.setContent {
            NuvioTheme {
                DownloadsScreenContent(
                    onBack = {},
                    onOpenDownload = {},
                    showAutoDownloads = false,
                    connectionHold = connection,
                    rechecks = DownloadRechecks.app,
                    sourceSearches = SourceReplacements.progress,
                    onChooseAnotherSource = null,
                    openDownloadsFolder = { true },
                    rememberDeletion = {},
                )
            }
        }
        compose.waitForIdle()
    }

    private fun item(id: String) = DownloadsRepository.uiState.value.items.first { it.id == id }

    @Test
    fun a_row_held_by_travel_mode_offers_download_now_and_starts_only_that_row() {
        connection.setTravelEnabled(true)
        show(travelHeld("t1", 1), travelHeld("t2", 2))

        compose.onAllNodesWithText("Auto · Waiting · Travel mode", substring = true).fetchSemanticsNodes().let {
            assertEquals(2, it.size, "each held row says why it waits")
        }
        compose.onAllNodesWithText("Paused", substring = true).fetchSemanticsNodes().let {
            assertTrue(it.isEmpty(), "a row held by Travel mode must not say Paused")
        }
        compose.onNodeWithContentDescription(text(Res.string.downloads_pause_description, "Pantheon S02E01")).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(Res.string.downloads_resume_description, "Pantheon S02E01")).assertDoesNotExist()

        compose.onNodeWithContentDescription(text(Res.string.downloads_download_now_description, "Pantheon S02E01"))
            .performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertEquals(DownloadStatus.Downloading, item("t1").status)
        assertEquals(listOf("t1"), backend.started)
        // The other row still waits for Travel mode.
        assertEquals(DownloadStatus.Paused, item("t2").status)
        assertTrue(item("t2").pausedByConnection)
        // A change of the hold does not stop the row the user started.
        connection.reportQuality(null)
        compose.waitForIdle()
        assertEquals(DownloadStatus.Downloading, item("t1").status)
    }

    @Test
    fun the_group_buttons_name_their_counts_and_take_only_rows_in_that_state() {
        connection.setTravelEnabled(true)
        show(
            stored("d1", "Downloading", 1),
            stored("d2", "Downloading", 2),
            stored("p1", "Paused", 3),
            travelHeld("t1", 4),
        )
        val pauseTwo = runBlocking { getPluralString(Res.plurals.downloads_pause_count, 2, 2) }
        assertEquals("Pause 2 downloads", pauseTwo)
        compose.onNodeWithText(pauseTwo).assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(DownloadStatus.Paused, item("d1").status)
        assertEquals(DownloadStatus.Paused, item("d2").status)
        assertTrue(item("t1").pausedByConnection, "pausing the group must not touch a row that waits for Travel mode")

        val resumeThree = text(Res.string.downloads_resume_paused_count, 3)
        assertEquals("Resume 3 paused", resumeThree)
        val startedBefore = backend.started.toList()
        compose.onNodeWithText(resumeThree).assertIsDisplayed().performClick()
        compose.waitForIdle()
        listOf("d1", "d2", "p1").forEach { assertEquals(DownloadStatus.Downloading, item(it).status, it) }
        assertEquals(DownloadStatus.Paused, item("t1").status, "resuming the group must not start a row that waits for Travel mode")
        assertTrue(item("t1").pausedByConnection)
        assertTrue("t1" !in backend.started - startedBefore.toSet())
    }

    @Test
    fun resuming_one_paused_row_leaves_the_others_paused() {
        show(stored("p1", "Paused", 1), stored("p2", "Paused", 2), stored("p3", "Paused", 3))
        compose.onNodeWithContentDescription(text(Res.string.downloads_resume_description, "Pantheon S02E02"))
            .performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(DownloadStatus.Downloading, item("p2").status)
        assertEquals(DownloadStatus.Paused, item("p1").status)
        assertEquals(DownloadStatus.Paused, item("p3").status)
        assertEquals(listOf("p2"), backend.started)

        // The same through the repository, so the screen cannot hide a resume of everything.
        DownloadsRepository.resumeDownload("p1")
        assertEquals(DownloadStatus.Downloading, item("p1").status)
        assertEquals(DownloadStatus.Paused, item("p3").status)
    }
}
