package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Always keep this show": stored per profile, and every automatic removal leaves the show alone. */
class AlwaysKeepShowTest {
    private val hour = 3_600_000L
    private val payloads = MemoryAutoDownloadPayloads()
    private var activeProfile = 1
    private var now = 1_000_000L
    private var store = AutoDownloadStore(payloads, nowEpochMs = { now }) { activeProfile }

    private val keptShow = testRule(showId = "tt-kept").copy(deleteAfterWatching = true)
    private val otherShow = testRule(showId = "tt-other").copy(deleteAfterWatching = true)

    private var items = listOf(
        testDownload(1, DownloadStatus.Completed, showId = "tt-kept", ruleKey = keptShow.key),
        testDownload(2, DownloadStatus.Completed, showId = "tt-kept", ruleKey = keptShow.key),
        testDownload(1, DownloadStatus.Completed, showId = "tt-other", ruleKey = otherShow.key),
    ).map { it.copy(fileName = "${it.id}.mp4") }
    private val removed = mutableListOf<String>()

    private fun feature() = DeleteAfterWatching(
        store = store,
        downloads = { items },
        isWatchedToTheEnd = { true },
        isInPlayer = { false },
        hasLaterEpisode = { _, _ -> true },
        removeDownload = { downloadId, _, stillWanted ->
            if (!stillWanted()) {
                AutoDownloadRemovalResult.Changed
            } else {
                removed += downloadId
                items = items.filterNot { it.id == downloadId }
                AutoDownloadRemovalResult.Removed
            }
        },
        nowEpochMs = { now },
    )

    private fun item(showId: String, episode: Int) = items.first { it.parentMetaId == showId && it.episodeNumber == episode }

    @Test
    fun the_show_key_is_the_rule_key_of_the_show_also_for_a_download_the_user_started() {
        val handStarted = testDownload(4, DownloadStatus.Completed, showId = "tt-kept", ruleKey = null)
        assertEquals(keptShow.key, handStarted.showKey)
        assertEquals(autoDownloadRuleKey("series", "tt-kept"), handStarted.showKey)
    }

    @Test
    fun a_save_from_before_the_setting_existed_loads_with_no_kept_shows() {
        payloads.saved[1] = """{"rules":[],"keptDownloadIds":["a"],"removals":[]}"""

        assertFalse(store.isShowKept(1, keptShow.key))
        assertEquals(emptySet(), store.keptShowKeys.value)
        assertTrue(store.isKept(1, "a"))
        // The old save is read, not set aside as unreadable.
        assertTrue(payloads.unreadable.isEmpty())
    }

    @Test
    fun keeping_a_show_is_saved_for_that_profile_only_and_can_be_turned_off() {
        assertTrue(store.setShowKept(1, keptShow.key, kept = true))
        assertTrue(store.isShowKept(1, keptShow.key))
        assertEquals(setOf(keptShow.key), store.keptShowKeys.value)
        assertTrue(AutoDownloadStore(payloads) { 1 }.isShowKept(1, keptShow.key), "kept after a restart")

        activeProfile = 2
        assertFalse(store.isShowKept(2, keptShow.key))
        assertEquals(emptySet(), store.keptShowKeys.value)
        // A change for a profile that is no longer active writes nothing.
        assertFalse(store.setShowKept(1, otherShow.key, kept = true))
        activeProfile = 1
        assertFalse(store.isShowKept(1, otherShow.key))

        assertTrue(store.setShowKept(1, keptShow.key, kept = false))
        assertFalse(store.isShowKept(1, keptShow.key))
        assertFalse(AutoDownloadStore(payloads) { 1 }.isShowKept(1, keptShow.key))
    }

    @Test
    fun a_blank_show_key_is_refused() {
        assertFalse(store.setShowKept(1, "  ", kept = true))
        assertEquals(emptySet(), store.keptShowKeys.value)
    }

    @Test
    fun a_watched_episode_of_a_kept_show_is_never_scheduled_but_another_shows_is() {
        store.upsert(1, keptShow)
        store.upsert(1, otherShow)
        val feature = feature()
        assertTrue(feature.setShowKept(1, keptShow.key, kept = true))

        assertFalse(feature.onLocalPlaybackCompleted(1, item("tt-kept", 1)))
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-other", 1)))

        assertEquals(listOf(item("tt-other", 1).id), store.removals(1).map { it.downloadId })
        now += 48 * hour
        val outcomes = feature.runDue(1)
        assertEquals(mapOf("tt-other-1-1" to AutoDownloadRemovalOutcome.Removed), outcomes)
        assertEquals(listOf("tt-other-1-1"), removed)
        assertTrue(items.any { it.id == "tt-kept-1-1" })
    }

    @Test
    fun keeping_a_show_cancels_the_removals_already_scheduled_for_it() {
        store.upsert(1, keptShow)
        store.upsert(1, otherShow)
        val feature = feature()
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-kept", 1)))
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-kept", 2)))
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-other", 1)))
        val before = store.currentCancelEpoch()

        assertTrue(feature.setShowKept(1, keptShow.key, kept = true))

        assertEquals(listOf("tt-other-1-1"), store.removals(1).map { it.downloadId })
        // A removal that read the old list before Keep sees the cancellation through its epoch.
        assertTrue(store.wasRemovalCancelledAfter(1, "tt-kept-1-1", before))
        assertTrue(store.wasRemovalCancelledAfter(1, "tt-kept-1-2", before))
        assertFalse(store.wasRemovalCancelledAfter(1, "tt-other-1-1", before))
        now += 48 * hour
        feature.runDue(1)
        assertEquals(listOf("tt-other-1-1"), removed)
    }

    @Test
    fun a_due_removal_of_a_kept_show_that_is_still_listed_is_cancelled_when_it_runs() {
        store.upsert(1, keptShow)
        val feature = feature()
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-kept", 1)))
        // Kept without the show's downloads known, so the scheduled removal stays in the list.
        assertTrue(store.setShowKept(1, keptShow.key, kept = true))
        assertEquals(1, store.removals(1).size)

        now += 48 * hour
        assertEquals(mapOf("tt-kept-1-1" to AutoDownloadRemovalOutcome.Cancelled), feature.runDue(1))
        assertTrue(removed.isEmpty())
        assertTrue(store.removals(1).isEmpty())
    }

    @Test
    fun delete_now_does_not_override_always_keep() {
        store.upsert(1, keptShow)
        val feature = feature()
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-kept", 1)))
        assertTrue(store.setShowKept(1, keptShow.key, kept = true))

        assertEquals(AutoDownloadRemovalOutcome.Cancelled, feature.deleteNow(1, "tt-kept-1-1"))
        assertTrue(removed.isEmpty())
    }

    @Test
    fun a_surprise_skip_of_a_kept_show_schedules_nothing_finished_or_not() {
        val feature = feature()
        assertTrue(feature.setShowKept(1, keptShow.key, kept = true))
        val unfinished = testDownload(5, DownloadStatus.Downloading, showId = "tt-kept")

        assertFalse(feature.scheduleSkipRemoval(1, item("tt-kept", 1)))
        assertFalse(feature.scheduleSkipRemoval(1, unfinished))
        assertTrue(feature.scheduleSkipRemoval(1, item("tt-other", 1)))
        assertEquals(listOf("tt-other-1-1"), store.removals(1).map { it.downloadId })
    }

    @Test
    fun turning_keep_off_lets_later_watches_schedule_again() {
        store.upsert(1, keptShow)
        val feature = feature()
        assertTrue(feature.setShowKept(1, keptShow.key, kept = true))
        assertFalse(feature.onLocalPlaybackCompleted(1, item("tt-kept", 1)))

        assertTrue(feature.setShowKept(1, keptShow.key, kept = false))
        assertTrue(feature.onLocalPlaybackCompleted(1, item("tt-kept", 1)))
    }

    @Test
    fun is_protected_covers_single_keep_and_show_keep() {
        store.keep(1, "tt-other-1-1")
        store.setShowKept(1, keptShow.key, kept = true)

        assertTrue(store.isProtected(1, item("tt-kept", 1)))
        assertTrue(store.isProtected(1, item("tt-other", 1)))
        assertFalse(store.isProtected(1, testDownload(2, DownloadStatus.Completed, showId = "tt-other")))
        activeProfile = 2
        assertFalse(store.isProtected(1, item("tt-kept", 1)), "another profile's state never protects")
    }

    @Test
    fun the_watched_clean_up_list_leaves_out_a_kept_show() {
        val candidates = cleanableWatchedDownloads(
            items = items,
            watchStatusOf = { DownloadWatchStatus(isWatched = true, watchedAtEpochMs = 1L) },
            keptShowKeys = setOf(keptShow.key),
            isSameFile = { a, b -> a == b },
        )
        assertEquals(listOf("tt-other-1-1"), candidates.map { it.item.id })
    }
}
