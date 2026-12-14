package com.nuvio.app.features.downloads

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick

/** The control above the list of the Downloads screen that shows [section]. */
internal fun SemanticsNodeInteractionsProvider.downloadsSectionTab(section: DownloadsSection): SemanticsNodeInteraction =
    onNodeWithTag(DownloadsSectionTagPrefix + section.name)

/** Shows [section] of the Downloads screen by pressing its control above the list. */
internal fun SemanticsNodeInteractionsProvider.openDownloadsSection(section: DownloadsSection) {
    downloadsSectionTab(section).performClick()
}

/**
 * Opens the menu at the end of the Downloads header. Find downloads on disk, Trip ready, Clean up
 * watched and Select are in it, and only exist while it is open.
 */
internal fun SemanticsNodeInteractionsProvider.openDownloadsMenu() {
    onNodeWithTag(DownloadsMenuTag).performClick()
}

/** The control of the library that lays its finished downloads out as [view]. It is there only while the library is shown. */
internal fun SemanticsNodeInteractionsProvider.libraryViewControl(view: DownloadsLibraryView): SemanticsNodeInteraction =
    onNodeWithTag(DownloadsLibraryViewTagPrefix + view.name)

/**
 * Shows the finished downloads of the library as the rows of a list, in place of the covers it opens
 * with. The rows have the buttons of each download; the covers keep them in a menu.
 */
internal fun SemanticsNodeInteractionsProvider.showLibraryAsList() {
    libraryViewControl(DownloadsLibraryView.List).performClick()
}

/** The cover of the finished movie whose download is [downloadId]. */
internal fun SemanticsNodeInteractionsProvider.movieCover(downloadId: String): SemanticsNodeInteraction =
    onNodeWithTag(DownloadsMovieCoverTagPrefix + downloadId)

/** The cover of the show [showId], which stands for all its finished episodes. */
internal fun SemanticsNodeInteractionsProvider.showCover(showId: String): SemanticsNodeInteraction =
    onNodeWithTag(DownloadsShowCoverTagPrefix + showId)
