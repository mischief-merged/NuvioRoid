package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DownloadNotificationsTest {
    private val episodes = (1..3).map { SeasonBatchEpisode("show:2:$it", 2, it, "Episode $it", null) }
    private fun request(eps: List<SeasonBatchEpisode> = episodes) = SeasonBatchRequest(
        "series", "show", "series", "The Show", null, null, null, 2, eps, BatchQuality.BestAvailable,
    )
    private fun summary(result: SeasonBatchEpisodeResult = SeasonBatchEpisodeResult.Completed) =
        SeasonBatchSummary(episodes.associateWith { result }, wasCancelled = false)

    @Test fun heldOncePerReason() {
        val decisions = DownloadNotificationDecisions()
        val reasons = setOf(DownloadHoldReason.Hotspot, DownloadHoldReason.StorageLimit)
        assertEquals(2, decisions.holds(reasons).size)
        repeat(4) { assertTrue(decisions.holds(reasons).isEmpty()) }
    }
    @Test fun clearedReasonCanBeRaisedAgain() {
        val decisions = DownloadNotificationDecisions()
        val reasons = setOf(DownloadHoldReason.DiskSpace)
        assertEquals(1, decisions.holds(reasons).size)
        decisions.holds(emptySet())
        assertEquals(1, decisions.holds(reasons).size)
    }
    @Test fun userPauseHasNoReason() {
        assertTrue(DownloadNotificationDecisions().holds(emptySet()).isEmpty())
    }
    @Test fun seasonCompletesOnce() {
        val decisions = DownloadNotificationDecisions()
        assertEquals(listOf(DownloadNotice.Season("The Show", 2, 3, 0)), decisions.season("run", request(), summary()))
        assertTrue(decisions.season("run", request(), summary()).isEmpty())
    }
    @Test fun partialFailureKeepsRequestedCount() {
        val outcomes = episodes.associateWith { if (it.episodeNumber == 2) SeasonBatchEpisodeResult.Failed else SeasonBatchEpisodeResult.Completed }
        assertEquals(listOf(DownloadNotice.Season("The Show", 2, 3, 1)), DownloadNotificationDecisions().season("run", request(), SeasonBatchSummary(outcomes, false)))
    }
    @Test fun singleItemsAndAutomaticEpisodesDoNotNotify() {
        val decisions = DownloadNotificationDecisions()
        val ep = episodes.take(1)
        assertTrue(decisions.season("one", request(ep), SeasonBatchSummary(ep.associateWith { SeasonBatchEpisodeResult.Completed }, false)).isEmpty())
        val film = ep.map { it.copy(movie = SeasonBatchMovie("film", "movie", "The Film")) }
        assertTrue(decisions.season("film", request(film), SeasonBatchSummary(film.associateWith { SeasonBatchEpisodeResult.Completed }, false)).isEmpty())
        assertTrue(decisions.season("auto", request().copy(autoDownloadRuleKey = "rule"), summary()).isEmpty())
        assertTrue(decisions.season("replacement", request().copy(replacesBadSource = true), summary()).isEmpty())
    }
    @Test fun switchOffConsumesEventsQuietly() {
        val decisions = DownloadNotificationDecisions()
        val off = DownloadNotificationContext(enabled = false)
        assertTrue(decisions.holds(setOf(DownloadHoldReason.Hotspot), off).isEmpty())
        assertTrue(decisions.season("run", request(), summary(), off).isEmpty())
        assertTrue(decisions.holds(setOf(DownloadHoldReason.Hotspot)).isEmpty())
        assertTrue(decisions.season("run", request(), summary()).isEmpty())
    }
    @Test fun frontmostDownloadsConsumesEventsQuietly() {
        val decisions = DownloadNotificationDecisions()
        val visible = DownloadNotificationContext(frontmostDownloads = true)
        assertTrue(decisions.holds(setOf(DownloadHoldReason.Hotspot), visible).isEmpty())
        assertTrue(decisions.season("run", request(), summary(), visible).isEmpty())
        assertTrue(decisions.holds(setOf(DownloadHoldReason.Hotspot)).isEmpty())
        assertTrue(decisions.season("run", request(), summary()).isEmpty())
    }
    @Test fun fullScreenVideoConsumesEventsQuietly() {
        val decisions = DownloadNotificationDecisions()
        val playing = DownloadNotificationContext(fullScreenVideo = true)
        assertTrue(decisions.holds(setOf(DownloadHoldReason.DiskSpace), playing).isEmpty())
        assertTrue(decisions.season("run", request(), summary(), playing).isEmpty())
        assertTrue(decisions.holds(setOf(DownloadHoldReason.DiskSpace)).isEmpty())
    }
    @Test fun cancelledAndPausedBatchesAreNotFinished() {
        val decisions = DownloadNotificationDecisions()
        assertTrue(decisions.season("cancel", request(), summary().copy(wasCancelled = true)).isEmpty())
        assertTrue(decisions.season("pause", request(), summary(SeasonBatchEpisodeResult.Paused)).isEmpty())
    }

    private fun item(status: DownloadStatus = DownloadStatus.Paused, episode: Int = 1) = DownloadItem(
        "item-$episode", "series", "show", "series", "show:2:$episode", "The Show",
        seasonNumber = 2, episodeNumber = episode, streamTitle = "private source",
        providerName = "private account", sourceUrl = "https://private.invalid/token", fileName = "/private/video.mp4",
        status = status, createdAtEpochMs = 1, updatedAtEpochMs = 1,
    )
    @Test fun userPauseAndTravelModeHaveNoHoldNotification() {
        assertTrue(downloadHoldReasons(listOf(item()), ConnectionHoldState(), DownloadFolderState()).isEmpty())
        val travel = ConnectionHoldState(travel = TravelState(enabled = true))
        assertTrue(downloadHoldReasons(listOf(item().copy(pausedByConnection = true, autoDownloadRuleKey = "rule")), travel, DownloadFolderState()).isEmpty())
    }
    @Test fun aggregateHoldsUseTypedReasonsAndSkipMovingFiles() {
        val items = listOf(item().copy(pausedByConnection = true), item(episode = 2).copy(pausedByConnection = true),
            item(episode = 3).copy(autoDownloadStop = AutoDownloadStop.TotalStorageLimit),
            item(episode = 4).copy(pausedByFolder = true), item(episode = 5).copy(pausedByFreeSpace = true))
        val reasons = downloadHoldReasons(items, ConnectionHoldState(pathReason = LimitedConnectionReason.Hotspot), DownloadFolderState(movingIds = setOf("item-4")))
        assertEquals(setOf(DownloadHoldReason.Hotspot, DownloadHoldReason.StorageLimit, DownloadHoldReason.DiskSpace), reasons)
        assertEquals(3, DownloadNotificationDecisions().holds(reasons).size)
    }
    @Test fun lowDataSignInSourceAndDiskFailureAreRecognized() {
        val waiting = item().copy(pausedByConnection = true)
        assertEquals(setOf(DownloadHoldReason.LowData), downloadHoldReasons(listOf(waiting), ConnectionHoldState(pathReason = LimitedConnectionReason.LowDataMode), DownloadFolderState()))
        assertEquals(setOf(DownloadHoldReason.BlockedNetwork), downloadHoldReasons(listOf(waiting), ConnectionHoldState(quality = LimitedConnectionReason.NetworkBlocksDownloads), DownloadFolderState()))
        assertEquals(setOf(DownloadHoldReason.SourceFailure), downloadHoldReasons(listOf(item(DownloadStatus.Failed)), ConnectionHoldState(), DownloadFolderState()))
        assertEquals(setOf(DownloadHoldReason.DiskSpace), downloadHoldReasons(listOf(item(DownloadStatus.Failed).copy(failureKind = DownloadFailureKind.NotEnoughSpace)), ConnectionHoldState(), DownloadFolderState()))
    }
    @Test fun inFlightSourceRetriesDoNotNotify() {
        val failed = item(DownloadStatus.Failed)
        assertTrue(downloadHoldReasons(listOf(failed), ConnectionHoldState(), DownloadFolderState(), setOf(failed.logicalContentKey)).isEmpty())
    }
    @Test fun savedHoldHistorySurvivesRestartAndClear() {
        val first = DownloadNotificationDecisions()
        first.holds(setOf(DownloadHoldReason.DiskSpace))
        val payload = kotlinx.serialization.json.Json.encodeToString(DownloadNotificationState.serializer(), first.state)
        val restored = DownloadNotificationDecisions(kotlinx.serialization.json.Json.decodeFromString(DownloadNotificationState.serializer(), payload))
        assertTrue(restored.holds(setOf(DownloadHoldReason.DiskSpace)).isEmpty())
        restored.holds(emptySet())
        assertEquals(1, restored.holds(setOf(DownloadHoldReason.DiskSpace)).size)
    }
    @Test fun pausedBatchFinishesAfterResumingAndOnlyOnce() {
        val decisions = DownloadNotificationDecisions()
        decisions.begin("run", request())
        decisions.finish("run", request(), summary(SeasonBatchEpisodeResult.Paused))
        val items = (1..3).map { item(episode = it) }
        assertTrue(decisions.observe(items, emptySet(), DownloadNotificationContext()).isEmpty())
        val completed = items.map { it.copy(status = DownloadStatus.Completed, localFileUri = "file:///private/video.mp4") }
        assertEquals(listOf(DownloadNotice.Season("The Show", 2, 3, 0)), decisions.observe(completed, emptySet(), DownloadNotificationContext()))
        assertTrue(decisions.observe(completed, emptySet(), DownloadNotificationContext()).isEmpty())
    }
    @Test fun verificationAndRunnerSummaryMustFinishFirst() {
        val decisions = DownloadNotificationDecisions()
        decisions.begin("run", request())
        val items = (1..3).map { item(DownloadStatus.Completed, it).copy(localFileUri = "file:///video.mp4") }
        assertTrue(decisions.observe(items, emptySet(), DownloadNotificationContext()).isEmpty())
        decisions.finish("run", request(), summary(SeasonBatchEpisodeResult.Paused))
        assertTrue(decisions.observe(items, setOf("item-1"), DownloadNotificationContext()).isEmpty())
        assertEquals(1, decisions.observe(items, emptySet(), DownloadNotificationContext()).size)
    }
    @Test fun removalCancelsBatchNotification() {
        val decisions = DownloadNotificationDecisions()
        decisions.begin("run", request())
        decisions.finish("run", request(), summary(SeasonBatchEpisodeResult.Paused))
        assertTrue(decisions.observe(emptyList(), emptySet(), DownloadNotificationContext()).isEmpty())
        assertTrue(decisions.state.batches.isEmpty())
    }
    @Test fun savedBatchCanFinishAfterRestart() {
        val decisions = DownloadNotificationDecisions()
        decisions.begin("run", request())
        val restored = DownloadNotificationDecisions(decisions.state)
        restored.restore()
        val items = (1..3).map { item(DownloadStatus.Completed, it).copy(localFileUri = "file:///video.mp4") }
        assertEquals(1, restored.observe(items, emptySet(), DownloadNotificationContext()).size)
        assertTrue(DownloadNotificationDecisions(restored.state).observe(items, emptySet(), DownloadNotificationContext()).isEmpty())
    }
    @Test fun privateTitleFragmentsAreNotAllowed() {
        listOf("https://host/video", "/private/video", "name@example.invalid", "C:\\private", "Show\nsecret").forEach {
            assertEquals(null, safeDownloadNotificationTitle(it))
        }
        assertEquals("The Show", safeDownloadNotificationTitle("The Show"))
        assertEquals("The Show: Another Season", safeDownloadNotificationTitle("The Show: Another Season"))
    }
    @Test fun partialFailureWordingUsesRequestedAndSuccessfulCounts() = kotlinx.coroutines.runBlocking {
        val text = downloadNotificationText(DownloadNotice.Season("The Show", 2, 3, 1))
        assertEquals("The Show — Season 2 finished", text.first)
        assertEquals("2 of 3 episodes are ready; 1 could not be downloaded.", text.second)
        DownloadHoldReason.entries.forEach { reason ->
            val body = downloadNotificationText(DownloadNotice.Held(reason)).second
            assertTrue(body.isNotBlank())
            assertTrue(listOf("https:", "/private", "private account", "private source").none { it in body })
        }
    }

    @Test fun windowFullScreenAlsoSuppressesPlaybackNotifications() {
        val screen = DownloadNotificationScreen(playback = true)
        assertTrue(!downloadNotificationContext(true, screen, false, true).allowsNotification)
        assertTrue(downloadNotificationContext(true, screen, false, false).allowsNotification)
        assertTrue(downloadNotificationContext(true, DownloadNotificationScreen(), false, true).allowsNotification)
    }

    @Test fun replacedFailuresClearWhenAnotherFileWorks() {
        val old = item(DownloadStatus.Failed)
        val replacement = old.copy(id = "replacement", status = DownloadStatus.Completed, localFileUri = "file:///video.mp4")
        assertTrue(downloadHoldReasons(listOf(old, replacement), ConnectionHoldState(), DownloadFolderState()).isEmpty())
        val badVideo = old.copy(status = DownloadStatus.Completed, framesCheck = DownloadFramesCheck.NotTheRealVideo, noWorkingSourceFound = true)
        assertEquals(setOf(DownloadHoldReason.SourceFailure), downloadHoldReasons(listOf(badVideo), ConnectionHoldState(), DownloadFolderState()))
    }
    @Test fun existingPausedOrDownloadingEpisodesAreNotReady() {
        for (status in listOf(DownloadStatus.Paused, DownloadStatus.Downloading)) {
            val decisions = DownloadNotificationDecisions()
            decisions.begin("existing", request())
            decisions.finish("existing", request(), summary(SeasonBatchEpisodeResult.AlreadyDownloaded))
            val items = (1..3).map { item(status, it) }
            assertTrue(decisions.observe(items, emptySet(), DownloadNotificationContext()).isEmpty())
            assertEquals(1, decisions.observe(items.map { it.copy(status = DownloadStatus.Completed,
                localFileUri = "file:///video.mp4") }, emptySet(), DownloadNotificationContext()).size)
        }
    }

    @Test fun automaticRecoveryIsSilentBeforeItsWatcherStarts() {
        val bad = item(DownloadStatus.Failed).copy(failureKind = DownloadFailureKind.SourceRefused)
        assertTrue(downloadHoldReasons(listOf(bad), ConnectionHoldState(), DownloadFolderState()).isEmpty())
        assertEquals(setOf(DownloadHoldReason.SourceFailure), downloadHoldReasons(
            listOf(bad.copy(noWorkingSourceFound = true)), ConnectionHoldState(), DownloadFolderState()))
        val placeholder = bad.copy(status = DownloadStatus.Completed, framesCheck = DownloadFramesCheck.NotTheRealVideo)
        assertTrue(downloadHoldReasons(listOf(placeholder), ConnectionHoldState(), DownloadFolderState()).isEmpty())
    }

}
