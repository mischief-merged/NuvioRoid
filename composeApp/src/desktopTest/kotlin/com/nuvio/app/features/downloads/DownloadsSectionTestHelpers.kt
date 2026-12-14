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
