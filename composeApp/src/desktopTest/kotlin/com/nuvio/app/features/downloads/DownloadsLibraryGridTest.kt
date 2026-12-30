package com.nuvio.app.features.downloads

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.NuvioToastController
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_delete
import nuvio.composeapp.generated.resources.action_play
import nuvio.composeapp.generated.resources.downloads_cover_open_show
import nuvio.composeapp.generated.resources.downloads_cover_open_show_description
import nuvio.composeapp.generated.resources.downloads_cover_show_in_list
import nuvio.composeapp.generated.resources.downloads_cover_status_description
import nuvio.composeapp.generated.resources.downloads_delete_confirm_trash
import nuvio.composeapp.generated.resources.downloads_delete_description
import nuvio.composeapp.generated.resources.downloads_delete_message_trash
import nuvio.composeapp.generated.resources.downloads_delete_title
import nuvio.composeapp.generated.resources.downloads_episodes
import nuvio.composeapp.generated.resources.downloads_play_description
import nuvio.composeapp.generated.resources.downloads_section_movies
import nuvio.composeapp.generated.resources.downloads_section_shows
import nuvio.composeapp.generated.resources.cw_action_go_to_details
import nuvio.composeapp.generated.resources.downloads_play_next_episode
import nuvio.composeapp.generated.resources.downloads_play_next_episode_description
import nuvio.composeapp.generated.resources.downloads_row_more_description
import nuvio.composeapp.generated.resources.downloads_section_active
import nuvio.composeapp.generated.resources.downloads_failed_count
import nuvio.composeapp.generated.resources.downloads_select
import nuvio.composeapp.generated.resources.downloads_select_description
import nuvio.composeapp.generated.resources.downloads_select_done
import nuvio.composeapp.generated.resources.downloads_status_drive_not_connected
import nuvio.composeapp.generated.resources.episodes_season
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The finished downloads of the library as covers, over the real repository and an in-memory store. */
@OptIn(ExperimentalTestApi::class)
class DownloadsLibraryGridTest {
    @get:Rule
    val compose = createComposeRule()

    private val backend = DownloadsScreenTest.FakeBackend()
    private val realBackend = DownloadsRepository.backend
    private val connection = ConnectionHold()
    private val opened = mutableListOf<String>()
    private val rememberedDeletions = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var world: FolderWorld? = null

    private fun clearBatchRuns() {
        SeasonDownloadDefaultsStorage.saveBatchRunsPayload(com.nuvio.app.features.profiles.ProfileRepository.activeProfileId, "")
    }

    @Before
    fun use_an_in_memory_store() {
        NuvioToastController.dismiss()
        clearBatchRuns()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
    }

    @After
    fun restore_the_real_repository() {
        NuvioToastController.dismiss()
        clearBatchRuns()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
        world?.close()
    }

    private fun text(resource: StringResource, vararg arguments: Any) = runBlocking { getString(resource, *arguments) }

    private fun text(resource: PluralStringResource, quantity: Int) = runBlocking { getPluralString(resource, quantity, quantity) }

    /** A finished movie. [extra] replaces the fields that say where its file is and how it was checked. */
    private fun movie(
        id: String,
        title: String,
        extra: String = ""","localFileUri":"file:/$id.mkv","downloadedBytes":100,"totalBytes":100,"verifiedBy":"Size"""",
    ) =
        """{"id":"$id","contentType":"movie","parentMetaType":"movie","videoId":"tt$id","parentMetaId":"tt$id","title":"$title",""" +
            """"streamTitle":"1080p","providerName":"Addon","sourceUrl":"https://example.com/$id.mkv","fileName":"$id.mkv",""" +
            """"status":"Completed","createdAtEpochMs":1,"updatedAtEpochMs":1$extra}"""

    private fun episode(id: String, number: Int) =
        """{"id":"$id","contentType":"series","parentMetaType":"series","seasonNumber":1,"episodeNumber":$number,""" +
            """"videoId":"ttshow:1:$number","parentMetaId":"ttshow","title":"Pantheon","streamTitle":"1080p","providerName":"Addon",""" +
            """"sourceUrl":"https://example.com/$id.mkv","fileName":"$id.mkv","status":"Completed","createdAtEpochMs":1,""" +
            """"updatedAtEpochMs":1,"localFileUri":"file:/$id.mkv","downloadedBytes":100,"totalBytes":100,"verifiedBy":"Size"}"""

    private fun show(
        vararg items: String,
        store: LibraryViewStore? = null,
        onOpenShowDetails: ((type: String, id: String, title: String) -> Unit)? = null,
    ) {
        backend.payload = """{"items":[${items.joinToString(",")}]}"""
        compose.setContent {
            NuvioTheme {
                DownloadsScreenContent(
                    onBack = {},
                    onOpenDownload = { opened += it.id },
                    showAutoDownloads = false,
                    autoDownloads = null,
                    surpriseMe = null,
                    folders = NoDownloadFolders,
                    connectionHold = connection,
                    rememberDeletion = { rememberedDeletions += it.id },
                    libraryViewStore = store,
                    onOpenShowDetails = onOpenShowDetails,
                )
            }
        }
        compose.waitForIdle()
    }

    /** The screen over real temporary download folders, which is where downloads can be selected and drives can be away. */
    private fun showInFolders(items: (FolderWorld) -> List<DownloadItem>) {
        val folderWorld = FolderWorld().also { world = it }
        val folderBackend = LocationsBackend(folderWorld)
        DownloadsRepository.backend = folderBackend
        folderBackend.payload = storedPayload(items(folderWorld))
        val folders = DesktopDownloadFolders(folderWorld.locations, folderWorld.validator, folderWorld.mover(), RepositoryDownloadsHooks)
        compose.setContent {
            NuvioTheme {
                DownloadsScreenContent(
                    onBack = {},
                    onOpenDownload = { opened += it.id },
                    showAutoDownloads = false,
                    autoDownloads = null,
                    folders = folders,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun movieIn(folderWorld: FolderWorld, location: DesktopDownloadLocation?, id: String): DownloadItem {
        val base = movieItem(id, locationId = location?.id, bytes = 5_000)
        val file = (location?.path ?: folderWorld.appFolder).resolve(base.fileName).writeVideo(id.hashCode())
        return base.copy(localFileUri = file.toUri().toString())
    }

    private fun tagStartsWith(prefix: String) = SemanticsMatcher("has a test tag that starts with $prefix") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    private fun isRadioButton() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

    private fun isButton() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    /** Opens the menu of a cover the way a long press, a secondary click and the menu key do. */
    private fun openCoverMenu(cover: androidx.compose.ui.test.SemanticsNodeInteraction) {
        cover.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
    }

    @Test
    fun the_library_opens_as_covers_with_one_for_each_movie_and_one_for_each_show() {
        show(movie("m1", "Film one"), movie("m2", "Film two"), episode("e1", 1), episode("e2", 2))

        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsSelected()
        compose.libraryViewControl(DownloadsLibraryView.List).assertIsNotSelected()
        compose.onAllNodes(tagStartsWith(DownloadsMovieCoverTagPrefix)).assertCountEquals(2)
        compose.onAllNodes(tagStartsWith(DownloadsShowCoverTagPrefix)).assertCountEquals(1)
        compose.onNodeWithText(text(Res.string.downloads_section_movies)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_section_shows)).assertExists()
        // Each cover is one button that says what pressing it does.
        compose.movieCover("m1")
            .assertIsDisplayed()
            .assert(isButton())
            .assertHasClickAction()
            .assertIsEnabled()
            .assert(hasContentDescription(text(Res.string.downloads_play_description, "Film one")))
        compose.movieCover("m2").assert(hasContentDescription(text(Res.string.downloads_play_description, "Film two")))
        compose.showCover("ttshow")
            .assert(isButton())
            .assertHasClickAction()
            .assert(
                hasContentDescription(
                    text(Res.string.downloads_cover_open_show_description, "Pantheon", text(Res.plurals.downloads_episodes, 2)),
                ),
            )
        // The title and the size are under the cover; a show says how many episodes it stands for.
        compose.onNodeWithText("Film one").assertIsDisplayed()
        compose.onNodeWithText("2 episodes • ${formatBytes(200L)}").assertExists()
        // The buttons of the rows are not on screen with the covers.
        compose.onAllNodesWithContentDescription(text(Res.string.downloads_delete_description, "Film one")).assertCountEquals(0)
    }

    @Test
    fun pressing_the_cover_of_a_movie_plays_that_download() {
        show(movie("m1", "Film one"), movie("m2", "Film two"))

        compose.movieCover("m2").performClick()
        compose.waitForIdle()

        assertEquals(listOf("m2"), opened)
    }

    @Test
    fun pressing_the_cover_of_a_show_opens_the_page_of_the_show() {
        show(episode("e1", 1), episode("e2", 2))

        compose.showCover("ttshow").performClick()
        compose.waitForIdle()

        compose.onNodeWithText(text(Res.string.episodes_season, 1)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(Res.string.downloads_play_description, "Pantheon S01E01")).assertExists()
        compose.showCover("ttshow").assertDoesNotExist()
        compose.libraryViewControl(DownloadsLibraryView.Covers).assertDoesNotExist()
        assertTrue(opened.isEmpty(), "opening the page of a show plays nothing")
    }

    @Test
    fun the_menu_of_a_show_cover_opens_the_show() {
        show(episode("e1", 1))

        openCoverMenu(compose.showCover("ttshow"))
        compose.onNodeWithText(text(Res.string.action_delete)).assertDoesNotExist()
        compose.onNodeWithText(text(Res.string.downloads_cover_open_show)).assert(isButton()).performClick()
        compose.waitForIdle()

        compose.onNodeWithText(text(Res.string.episodes_season, 1)).assertIsDisplayed()
    }

    @Test
    fun delete_in_the_menu_of_a_cover_asks_as_the_row_does_and_moves_the_file_to_the_trash() {
        show(movie("m1", "Film one"))

        openCoverMenu(compose.movieCover("m1"))
        compose.onNodeWithText(text(Res.string.action_play)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.action_delete)).assert(isButton()).performClick()
        compose.waitForIdle()

        // The same question the delete button of the row asks, and nothing is removed before the answer.
        compose.onNodeWithText(text(Res.string.downloads_delete_title, "Film one")).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_delete_message_trash)).assertIsDisplayed()
        assertTrue(backend.trashed.isEmpty(), "nothing is deleted before the answer")
        assertTrue(rememberedDeletions.isEmpty())

        compose.onNodeWithText(text(Res.string.downloads_delete_confirm_trash)).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { backend.trashed.isNotEmpty() }
        compose.waitForIdle()

        assertEquals(listOf("file:/m1.mkv"), backend.trashed.toList())
        assertEquals(listOf("m1"), rememberedDeletions.toList())
        assertTrue(backend.removedOutright.isEmpty(), "the file was deleted outright")
        assertTrue(DownloadsRepository.uiState.value.items.isEmpty())
        assertTrue(opened.isEmpty())
    }

    @Test
    fun play_in_the_menu_of_a_cover_plays_the_download() {
        show(movie("m1", "Film one"))

        openCoverMenu(compose.movieCover("m1"))
        compose.onNodeWithText(text(Res.string.action_play)).performClick()
        compose.waitForIdle()

        assertEquals(listOf("m1"), opened)
    }

    @Test
    fun show_in_list_in_the_menu_of_a_cover_shows_the_rows() {
        show(movie("m1", "Film one"))

        openCoverMenu(compose.movieCover("m1"))
        compose.onNodeWithText(text(Res.string.downloads_cover_show_in_list)).performClick()
        compose.waitForIdle()

        compose.libraryViewControl(DownloadsLibraryView.List).assertIsSelected()
        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsNotSelected()
        compose.movieCover("m1").assertDoesNotExist()
        compose.onNodeWithContentDescription(text(Res.string.downloads_delete_description, "Film one")).assertIsDisplayed()
    }

    @Test
    fun the_two_layouts_are_two_controls_and_the_chosen_one_is_selected() {
        show(movie("m1", "Film one"))
        val covers = compose.libraryViewControl(DownloadsLibraryView.Covers)
        val list = compose.libraryViewControl(DownloadsLibraryView.List)

        covers.assertIsDisplayed().assert(isRadioButton()).assertHasClickAction().assertIsSelected()
        list.assertIsDisplayed().assert(isRadioButton()).assertHasClickAction().assertIsNotSelected()

        list.performClick()
        compose.waitForIdle()
        list.assertIsSelected()
        covers.assertIsNotSelected()
        compose.movieCover("m1").assertDoesNotExist()
        compose.onNodeWithContentDescription(text(Res.string.downloads_play_description, "Film one")).assertIsDisplayed()

        covers.performClick()
        compose.waitForIdle()
        covers.assertIsSelected()
        list.assertIsNotSelected()
        compose.movieCover("m1").assertIsDisplayed()
    }

    @Test
    fun finish_within_leaves_only_the_covers_that_fit() {
        show(
            movie("short", "Short film", extra = ""","knownRuntimeMinutes":30"""),
            movie("long", "Long film", extra = ""","knownRuntimeMinutes":121"""),
        )
        compose.movieCover("short").assertExists()
        compose.movieCover("long").assertExists()

        compose.onNodeWithText("Finish within").performClick()
        compose.onNodeWithText("30 minutes").performClick()
        compose.waitForIdle()

        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsSelected()
        compose.movieCover("short").assertExists()
        compose.movieCover("long").assertDoesNotExist()
    }

    @Test
    fun selecting_shows_the_list_and_ending_it_brings_the_covers_back() {
        showInFolders { folderWorld -> listOf(movieIn(folderWorld, null, "one"), movieIn(folderWorld, null, "two")) }
        compose.movieCover("one").assertExists()

        compose.openDownloadsMenu()
        compose.onNodeWithText(text(Res.string.downloads_select)).performClick()
        compose.waitForIdle()

        // The downloads are chosen in the list, and the layout cannot be changed meanwhile.
        compose.libraryViewControl(DownloadsLibraryView.List).assertIsSelected().assertIsNotEnabled()
        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsNotSelected().assertIsNotEnabled()
        compose.movieCover("one").assertDoesNotExist()
        compose.onNodeWithContentDescription(text(Res.string.downloads_select_description, "Film one")).assertIsDisplayed()

        compose.onNodeWithText(text(Res.string.downloads_select_done)).performClick()
        compose.waitForIdle()

        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsSelected().assertIsEnabled()
        compose.movieCover("one").assertExists()
        compose.movieCover("two").assertExists()
        compose.onAllNodesWithContentDescription(text(Res.string.downloads_select_description, "Film one")).assertCountEquals(0)
    }

    @Test
    fun a_cover_whose_file_is_on_an_unplugged_drive_says_so_and_does_not_play() {
        // The cover says what the row of the list says.
        val notConnected = "Waiting · drive not connected"
        showInFolders { folderWorld ->
            val drive = folderWorld.driveLocation("Archive")
            val onDrive = movieIn(folderWorld, drive, "one")
            folderWorld.unplug("Archive")
            listOf(onDrive, movieIn(folderWorld, null, "two"))
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(DownloadsCoverStatusTagPrefix + "one").fetchSemanticsNodes().isNotEmpty()
        }

        // What the row of the list says is on the cover, and is read out with it.
        compose.onNodeWithTag(DownloadsCoverStatusTagPrefix + "one").assertTextEquals(notConnected)
        compose.movieCover("one")
            .assertIsNotEnabled()
            .assert(hasContentDescription(text(Res.string.downloads_cover_status_description, "Film one", notConnected)))
        compose.onAllNodesWithTag(DownloadsCoverStatusTagPrefix + "two").assertCountEquals(0)
        compose.movieCover("two").assertIsEnabled()

        compose.movieCover("one").performClick()
        compose.waitForIdle()
        assertTrue(opened.isEmpty(), "a download that cannot be reached must not be played")

        // The menu still has what the row offers for it, and no way to play it.
        openCoverMenu(compose.movieCover("one"))
        compose.onNodeWithText(text(Res.string.action_play)).assertDoesNotExist()
        compose.onNodeWithText(text(Res.string.action_delete)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_cover_show_in_list)).assertIsDisplayed()
    }

    @Test
    fun the_chosen_layout_is_saved_where_the_screen_keeps_it() {
        val saved = mutableListOf<String>()
        show(movie("m1", "Film one"), store = LibraryViewStore(load = { null }, save = { saved += it }))

        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsSelected()
        compose.libraryViewControl(DownloadsLibraryView.List).performClick()
        compose.waitForIdle()
        compose.libraryViewControl(DownloadsLibraryView.Covers).performClick()
        compose.waitForIdle()

        assertEquals(listOf("List", "Covers"), saved)
    }

    @Test
    fun the_screen_opens_in_the_layout_that_was_kept() {
        show(movie("m1", "Film one"), store = LibraryViewStore(load = { "List" }, save = {}))

        compose.libraryViewControl(DownloadsLibraryView.List).assertIsSelected()
        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsNotSelected()
        compose.onAllNodes(tagStartsWith(DownloadsMovieCoverTagPrefix)).assertCountEquals(0)
    }

    @Test
    fun a_kept_name_that_is_no_layout_opens_the_covers() {
        show(movie("m1", "Film one"), store = LibraryViewStore(load = { "Shelves" }, save = {}))

        compose.libraryViewControl(DownloadsLibraryView.Covers).assertIsSelected()
    }

    @Test
    fun a_show_cover_menu_plays_the_next_episode_and_goes_to_the_show_page() {
        val pages = mutableListOf<Triple<String, String, String>>()
        show(episode("e2", 2), episode("e1", 1), onOpenShowDetails = { type, id, title -> pages += Triple(type, id, title) })

        openCoverMenu(compose.showCover("ttshow"))
        compose.onNodeWithText(text(Res.string.downloads_play_next_episode)).assert(isButton()).performClick()
        compose.waitForIdle()
        // The first episode not watched, in the order of the show.
        assertEquals(listOf("e1"), opened)

        openCoverMenu(compose.showCover("ttshow"))
        compose.onNodeWithText(text(Res.string.cw_action_go_to_details)).assert(isButton()).performClick()
        compose.waitForIdle()
        assertEquals(listOf(Triple("series", "ttshow", "Pantheon")), pages)
    }

    @Test
    fun a_show_row_menu_offers_more_than_moving() {
        val pages = mutableListOf<String>()
        show(episode("e1", 1), episode("e2", 2), onOpenShowDetails = { _, id, _ -> pages += id })
        compose.showLibraryAsList()

        compose.openDownloadRowMenu(text(Res.string.downloads_row_more_description, "Pantheon"))
        compose.onNode(hasContentDescription(text(Res.string.downloads_play_next_episode_description, "Pantheon")))
            .assert(isButton())
            .assertTextEquals(text(Res.string.downloads_play_next_episode))
            .performClick()
        compose.waitForIdle()
        assertEquals(listOf("e1"), opened)

        compose.openDownloadRowMenu(text(Res.string.downloads_row_more_description, "Pantheon"))
        compose.onNodeWithText(text(Res.string.cw_action_go_to_details)).assert(isButton()).performClick()
        compose.waitForIdle()
        assertEquals(listOf("ttshow"), pages)
    }

    @Test
    fun a_show_row_has_no_menu_where_it_offers_nothing() {
        // Its only episode has no file to play, the screen opens no show page and there are no folders to move to.
        show(episode("e1", 1).replace("\"localFileUri\":\"file:/e1.mkv\",", ""))
        compose.showLibraryAsList()

        compose.onAllNodes(hasContentDescription(text(Res.string.downloads_row_more_description, "Pantheon"))).assertCountEquals(0)
    }

    @Test
    fun failed_downloads_are_a_group_of_their_own_under_what_is_still_on_its_way() {
        show(
            """{"id":"f1","contentType":"movie","parentMetaType":"movie","videoId":"ttf1","parentMetaId":"ttf1","title":"Broken film",""" +
                """"streamTitle":"1080p","providerName":"Addon","sourceUrl":"https://example.com/f1.mkv","fileName":"f1.mkv",""" +
                """"status":"Failed","errorMessage":"The download stopped","createdAtEpochMs":1,"updatedAtEpochMs":1}""",
            """{"id":"p1","contentType":"movie","parentMetaType":"movie","videoId":"ttp1","parentMetaId":"ttp1","title":"Waiting film",""" +
                """"streamTitle":"1080p","providerName":"Addon","sourceUrl":"https://example.com/p1.mkv","fileName":"p1.mkv",""" +
                """"status":"Paused","downloadedBytes":10,"totalBytes":100,"createdAtEpochMs":2,"updatedAtEpochMs":2}""",
        )
        compose.openDownloadsSection(DownloadsSection.Downloading)

        fun top(node: androidx.compose.ui.test.SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInRoot.top
        val inProgress = compose.onNode(
            androidx.compose.ui.test.hasText(text(Res.string.downloads_section_active)) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
        )
        val failedHeading = compose.onNode(
            androidx.compose.ui.test.hasText(text(Res.plurals.downloads_failed_count, 1)) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
        )
        inProgress.assertIsDisplayed()
        failedHeading.assertIsDisplayed()
        val waiting = compose.onNodeWithText("Waiting film")
        val broken = compose.onNodeWithText("Broken film")
        // In progress, then the waiting download, then the failed heading, then the failed download.
        val order = listOf(top(inProgress), top(waiting), top(failedHeading), top(broken))
        assertEquals(order.sorted(), order)
        assertEquals(4, order.toSet().size)
    }
}
