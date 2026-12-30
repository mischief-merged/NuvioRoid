package com.nuvio.app.features.downloads

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.details.MetaDetails
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_always_keep_show
import nuvio.composeapp.generated.resources.downloads_row_more_description
import nuvio.composeapp.generated.resources.downloads_show_always_kept
import nuvio.composeapp.generated.resources.downloads_stop_always_keep_show
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/** "Always keep this show" in the menus of a show on the Downloads screen, and the label it puts under the show. */
@OptIn(ExperimentalTestApi::class)
class AlwaysKeepShowUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val backend = DownloadsScreenTest.FakeBackend()
    private val realBackend = DownloadsRepository.backend
    private val showKey = autoDownloadRuleKey("series", "ttshow")

    private class KeepingController : AutoDownloadController {
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(50)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override val usesSystemTrash = true
        override val keptShowKeys = MutableStateFlow<Set<String>>(emptySet())
        val changes = mutableListOf<Pair<String, Boolean>>()

        override fun setShowKept(profileId: Int, showKey: String, kept: Boolean) {
            changes += showKey to kept
            keptShowKeys.value = if (kept) keptShowKeys.value + showKey else keptShowKeys.value - showKey
        }

        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) = Unit
        override fun turnOff(profileId: Int, ruleKey: String) = Unit
        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit
        override fun keepDownload(profileId: Int, downloadId: String) = Unit
        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit
        override fun checkNow() = Unit
    }

    private val controller = KeepingController()

    @Before
    fun use_an_in_memory_store() {
        NuvioToastController.dismiss()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
    }

    @After
    fun restore_the_real_repository() {
        NuvioToastController.dismiss()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
    }

    private fun text(resource: StringResource, vararg arguments: Any) = runBlocking { getString(resource, *arguments) }

    private fun isButton() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    private fun episode(id: String, number: Int) =
        """{"id":"$id","contentType":"series","parentMetaType":"series","seasonNumber":1,"episodeNumber":$number,""" +
            """"videoId":"ttshow:1:$number","parentMetaId":"ttshow","title":"Pantheon","streamTitle":"1080p","providerName":"Addon",""" +
            """"sourceUrl":"https://example.com/$id.mkv","fileName":"$id.mkv","status":"Completed","createdAtEpochMs":1,""" +
            """"updatedAtEpochMs":1,"localFileUri":"file:/$id.mkv","downloadedBytes":100,"totalBytes":100,"verifiedBy":"Size"}"""

    private fun show(initialShowId: String? = null) {
        backend.payload = """{"items":[${episode("e1", 1)},${episode("e2", 2)}]}"""
        compose.setContent {
            NuvioTheme {
                DownloadsScreenContent(
                    onBack = {},
                    onOpenDownload = {},
                    initialShowId = initialShowId,
                    showAutoDownloads = false,
                    autoDownloads = controller,
                    surpriseMe = null,
                    folders = NoDownloadFolders,
                    connectionHold = ConnectionHold(),
                    rememberDeletion = {},
                )
            }
        }
        compose.waitForIdle()
    }

    private fun toggle() = compose.onNodeWithTag(DownloadsAlwaysKeepShowTag)

    @Test
    fun the_show_cover_menu_toggles_always_keep_and_the_cover_says_always_kept() {
        show()
        compose.onAllNodesWithTag(DownloadsShowAlwaysKeptTag, useUnmergedTree = true).assertCountEquals(0)

        compose.showCover("ttshow").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        toggle().assert(isButton()).assertTextEquals(text(Res.string.downloads_always_keep_show)).performClick()
        compose.waitForIdle()

        assertEquals(listOf(showKey to true), controller.changes)
        compose.onNodeWithTag(DownloadsShowAlwaysKeptTag, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals(text(Res.string.downloads_show_always_kept))

        compose.showCover("ttshow").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        toggle().assertTextEquals(text(Res.string.downloads_stop_always_keep_show)).performClick()
        compose.waitForIdle()

        assertEquals(listOf(showKey to true, showKey to false), controller.changes)
        compose.onAllNodesWithTag(DownloadsShowAlwaysKeptTag, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun the_show_row_menu_toggles_always_keep_and_the_row_says_always_kept() {
        show()
        compose.showLibraryAsList()

        compose.openDownloadRowMenu(text(Res.string.downloads_row_more_description, "Pantheon"))
        toggle().assert(isButton()).assertTextEquals(text(Res.string.downloads_always_keep_show)).performClick()
        compose.waitForIdle()

        assertEquals(listOf(showKey to true), controller.changes)
        compose.onNodeWithTag(DownloadsShowAlwaysKeptTag, useUnmergedTree = true).assertIsDisplayed()

        compose.openDownloadRowMenu(text(Res.string.downloads_row_more_description, "Pantheon"))
        toggle().assertTextEquals(text(Res.string.downloads_stop_always_keep_show)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(showKey to true, showKey to false), controller.changes)
    }

    @Test
    fun the_open_shows_header_menu_toggles_always_keep() {
        show(initialShowId = "ttshow")

        compose.onNodeWithTag(DownloadsMenuTag).performClick()
        compose.waitForIdle()
        toggle().assert(isButton()).assertTextEquals(text(Res.string.downloads_always_keep_show)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(showKey to true), controller.changes)

        compose.onNodeWithTag(DownloadsMenuTag).performClick()
        compose.waitForIdle()
        toggle().assertTextEquals(text(Res.string.downloads_stop_always_keep_show)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(showKey to true, showKey to false), controller.changes)
    }
}
