package com.nuvio.app.features.downloads

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoDownloadMixTest {
    private val episodes = (1..8).map { testEpisode(it) }
    private fun rule(mix: AutoDownloadMix) = testRule().copy(mix = mix)
    private fun plan(rule: AutoDownloadRule, watched: Set<Int> = emptySet(), items: List<DownloadItem> = emptyList()) =
        planAutoDownload(rule, episodes, { it.episodeNumber in watched }, items)
    private fun refill(rule: AutoDownloadRule, pool: List<SeasonBatchEpisode> = episodes) =
        refillRandomEpisodes(rule, pool, { true }, emptyList(), pick = { it.first() })
    private fun numbers(plan: AutoDownloadPlan) = plan.window.map { it.episodeNumber }

    @Test fun next_alone_starts_after_the_last_watched_episode() {
        assertEquals(listOf(5, 6), numbers(plan(rule(AutoDownloadMix(nextUnwatched = 2)), setOf(1, 4))))
    }

    @Test fun latest_alone_includes_watched_episodes_but_old_latest_keeps_its_meaning() {
        assertEquals(listOf(7, 8), numbers(plan(rule(AutoDownloadMix(latestReleased = 2)), setOf(8))))
        assertEquals(listOf(7), numbers(plan(testRule(2, AutoDownloadScope.LatestReleased), setOf(8))))
    }

    @Test fun random_alone_uses_only_saved_picks_and_planning_is_repeatable() {
        val rule = rule(AutoDownloadMix(randomRewatch = 2)).copy(randomEpisodeKeys = listOf("1|2", "1|5"))
        assertEquals(listOf(2, 5), numbers(plan(rule, (1..8).toSet())))
        assertEquals(plan(rule), plan(rule))
    }

    @Test fun disabled_random_parts_and_removed_saved_picks_are_not_planned() {
        val saved = rule(AutoDownloadMix(randomRewatch = 1)).copy(randomEpisodeKeys = listOf("1|1", "1|2"))
        assertEquals(listOf(1), numbers(plan(saved)))
        assertTrue(plan(saved.copy(ownedEpisodeKeys = setOf("1|1"))).window.isEmpty())
        assertTrue(plan(saved.copy(mix = AutoDownloadMix())).window.isEmpty())
    }

    @Test fun combined_parts_overlap_and_download_each_episode_once() {
        val rule = rule(AutoDownloadMix(2, 2, 2)).copy(randomEpisodeKeys = listOf("1|2", "1|7"))
        val plan = plan(rule, setOf(2, 6))
        assertEquals(listOf(2, 7, 8), numbers(plan))
        assertEquals(listOf(2, 7, 8), plan.toDownload.map { it.episodeNumber })
    }

    @Test fun a_manual_copy_counts_for_every_part_and_pending_removals_are_not_queued() {
        val rule = rule(AutoDownloadMix(2, 2, 1)).copy(randomEpisodeKeys = listOf("1|7"))
        val copy = testDownload(7, DownloadStatus.Completed)
        val plan = plan(rule, items = listOf(copy))
        assertEquals(listOf(1, 2, 8), plan.toDownload.map { it.episodeNumber })
        val pending = planAutoDownload(rule, episodes, { false }, listOf(copy), setOf(copy.id))
        assertFalse(pending.window.any { it.episodeNumber == 7 })
    }

    @Test fun each_part_can_keep_twenty_and_specials_are_never_picked() {
        val pool = (1..40).map { testEpisode(it) } + testEpisode(1, season = 0)
        val rule = refillRandomEpisodes(rule(AutoDownloadMix(20, 20, 20)), pool,
            { it.episodeNumber <= 20 }, emptyList(), pick = { it.first() })
        val plan = planAutoDownload(rule, pool, { it.episodeNumber <= 20 }, emptyList())
        assertEquals(20, rule.randomEpisodeKeys.size)
        assertEquals(40, plan.window.size)
        assertTrue(plan.window.all { it.seasonNumber > 0 })
        assertEquals(AutoDownloadMix(0, 20, 20), AutoDownloadMix(-1, 21, 50).normalized())
    }

    @Test fun picks_are_seedable_and_come_only_from_watched_regular_episodes() {
        val pool = episodes + testEpisode(1, season = 0)
        fun pick() = refillRandomEpisodes(rule(AutoDownloadMix(randomRewatch = 3)), pool,
            { it.episodeNumber < 5 }, emptyList(), pick = randomEpisodePicker(Random(72)))
        assertEquals(pick(), pick())
        assertTrue(pick().randomEpisodeKeys.all { it in (1..4).map { n -> "1|$n" } })
    }

    @Test fun existing_slots_stay_put_and_only_missing_slots_refill() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 3)))
        val next = refill(first.retireRandom(setOf(first.randomEpisodeKeys[1])))
        assertEquals(listOf("1|1", "1|3", "1|4"), next.randomEpisodeKeys)
        assertEquals(next, refill(next))
    }

    @Test fun no_repeat_until_every_other_watched_episode_has_a_turn() {
        var rule = rule(AutoDownloadMix(randomRewatch = 1))
        val picks = mutableListOf<String>()
        repeat(16) {
            rule = refill(rule)
            picks += rule.randomEpisodeKeys.single()
            rule = rule.retireRandom(rule.randomEpisodeKeys.toSet())
        }
        assertEquals((1..8).map { "1|$it" }, picks.take(8))
        assertEquals(picks.take(8), picks.drop(8))
    }

    @Test fun disappearing_completed_picks_refill_but_unfinished_picks_are_retried() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 2)))
        assertEquals(first, refill(first))
        val removed = first.copy(ownedEpisodeKeys = setOf("1|1"))
        assertEquals(listOf("1|2", "1|3"), refill(removed).randomEpisodeKeys)
    }

    @Test fun a_pool_too_small_fills_every_available_slot_even_after_the_only_episode_retires() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 20)), listOf(testEpisode(1)))
        assertEquals(listOf("1|1"), first.randomEpisodeKeys)
        val next = refill(first.retireRandom(setOf("1|1")), listOf(testEpisode(1)))
        assertEquals(first.randomEpisodeKeys, next.randomEpisodeKeys)
        assertEquals(next, refill(next, listOf(testEpisode(1))))
    }

    @Test fun shuffle_of_the_whole_pool_refills_in_turn_order_and_stays_stable_after_restart() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 8)))
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        store.upsert(1, first)
        store.upsert(1, first, shuffleRandom = true)
        val restored = AutoDownloadStore(payloads) { 1 }.currentRules().single()
        val next = refill(restored)
        assertEquals(first.randomEpisodeKeys, next.randomEpisodeKeys)
        assertTrue(next.randomRetiredKeys.isEmpty())
        assertEquals(next, refill(next))
    }

    @Test fun a_retired_slot_refills_when_every_other_episode_is_already_selected() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 8)))
        val next = refill(first.retireRandom(setOf("1|1")))
        assertEquals((2..8).map { "1|$it" } + "1|1", next.randomEpisodeKeys)
        assertEquals(next.randomEpisodeKeys, next.randomHistory)
        assertEquals(next, refill(next))
    }

    @Test fun exhausted_pools_refill_the_least_recent_retired_episode_first() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 3)), episodes.take(3))
        val retired = first.retireRandom(setOf("1|1", "1|2"))
            .copy(mix = AutoDownloadMix(randomRewatch = 2))
        val next = refill(retired, episodes.take(3))
        assertEquals(listOf("1|3", "1|1"), next.randomEpisodeKeys)
        assertEquals(listOf("1|2", "1|3", "1|1"), next.randomHistory)
    }

    @Test fun pending_removals_still_block_an_exhausted_pool_until_the_file_is_gone() {
        val pool = episodes.take(2)
        val first = refill(rule(AutoDownloadMix(randomRewatch = 2)), pool)
            .copy(ownedEpisodeKeys = setOf("1|1"))
        val item = testDownload(1, DownloadStatus.Completed)
        val held = refillRandomEpisodes(first, pool, { true }, listOf(item), setOf(item.id), pick = { it.first() })
        assertEquals(listOf("1|2"), held.randomEpisodeKeys)
        assertEquals(held, refillRandomEpisodes(held, pool, { true }, listOf(item), setOf(item.id), pick = { it.first() }))
        val next = refill(held, pool)
        assertEquals(listOf("1|2", "1|1"), next.randomEpisodeKeys)
        assertTrue(next.ownedEpisodeKeys.isEmpty())
        assertEquals(listOf(1, 2), planAutoDownload(next, pool, { true }, emptyList()).toDownload.map { it.episodeNumber })
    }

    @Test fun shuffle_uses_other_episodes_first_then_reuses_in_turn_when_the_pool_is_small() {
        val first = refill(rule(AutoDownloadMix(randomRewatch = 2)), episodes.take(3))
        val shuffled = refill(first.retireRandom(first.randomEpisodeKeys.toSet()), episodes.take(3))
        assertEquals(listOf("1|3", "1|1"), shuffled.randomEpisodeKeys)
    }

    @Test fun every_shuffle_slot_uses_other_episodes_before_any_retired_episode_returns() {
        val first = rule(AutoDownloadMix(randomRewatch = 2)).copy(
            randomEpisodeKeys = listOf("1|1", "1|3"), randomHistory = listOf("1|1", "1|2", "1|3"),
        )
        val next = refill(first.retireRandom(first.randomEpisodeKeys.toSet()), episodes.take(4))
        assertEquals(listOf("1|4", "1|2"), next.randomEpisodeKeys)
        assertEquals(next, refill(next, episodes.take(4)))
        val following = refill(next.retireRandom(next.randomEpisodeKeys.toSet()), episodes.take(4))
        assertEquals(listOf("1|1", "1|3"), following.randomEpisodeKeys)
    }

    @Test fun a_saved_shuffle_keeps_its_retired_group_when_more_slots_are_enabled_after_restart() {
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        val first = rule(AutoDownloadMix(randomRewatch = 2)).copy(
            randomEpisodeKeys = listOf("1|1", "1|3"), randomHistory = listOf("1|1", "1|2", "1|3"),
        )
        store.upsert(1, first)
        store.upsert(1, first.copy(mix = AutoDownloadMix(randomRewatch = 1)), shuffleRandom = true)
        store.update(1, first.key) { refill(it, episodes.take(4)) }
        assertEquals(listOf("1|4"), store.currentRules().single().randomEpisodeKeys)
        val restarted = AutoDownloadStore(payloads) { 1 }
        restarted.upsert(1, first)
        val next = refill(restarted.currentRules().single(), episodes.take(4))
        assertEquals(listOf("1|4", "1|2"), next.randomEpisodeKeys)
        assertEquals(next, refill(next, episodes.take(4)))
    }

    @Test fun separate_completions_preserve_all_retired_picks_until_other_episodes_have_a_turn() {
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        store.upsert(1, rule(AutoDownloadMix(randomRewatch = 2)).copy(
            randomEpisodeKeys = listOf("1|1", "1|3"), randomHistory = listOf("1|1", "1|2", "1|3"),
        ))
        store.completePlayback(1, testDownload(1, DownloadStatus.Completed), dueAtEpochMs = 1)
        val restarted = AutoDownloadStore(payloads) { 1 }
        restarted.completePlayback(1, testDownload(3, DownloadStatus.Completed), dueAtEpochMs = 2)
        val next = refill(restarted.currentRules().single(), episodes.take(4))
        assertEquals(listOf("1|4", "1|2"), next.randomEpisodeKeys)
        assertEquals(next, refill(next, episodes.take(4)))
    }

    @Test fun picks_history_and_mix_survive_a_store_restart_and_profile_switch() {
        var profile = 1
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { profile }
        val rule = refill(rule(AutoDownloadMix(3, 10, 5)))
        store.upsert(1, rule)
        profile = 2
        assertTrue(store.currentRules().isEmpty())
        assertFalse(store.upsert(1, rule))
        profile = 1
        val restored = AutoDownloadStore(payloads) { profile }.currentRules().single()
        assertEquals(rule, restored)
        assertEquals(rule, refill(restored))
    }

    @Test fun original_payloads_load_without_a_mix_or_a_change_in_behavior() {
        val payloads = MemoryAutoDownloadPayloads()
        payloads.saved[1] = """{"rules":[{"parentMetaType":"series","parentMetaId":"tt1","title":"Show","keepCount":7,"scope":"LatestReleased","ownedEpisodeKeys":["1|1"]}]}"""
        val rule = AutoDownloadStore(payloads) { 1 }.currentRules().single()
        assertEquals(null, rule.mix)
        assertEquals(testRule(7, AutoDownloadScope.LatestReleased, owned = setOf("1|1")), rule)
        assertTrue(plan(rule, (1..8).toSet()).window.isEmpty())
    }

    @Test fun editing_counts_preserves_current_picks_and_shuffle_is_explicit() {
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { 1 }
        val first = refill(rule(AutoDownloadMix(randomRewatch = 2)))
        store.upsert(1, first)
        store.upsert(1, rule(AutoDownloadMix(3, 0, 2)))
        assertEquals(first.randomEpisodeKeys, store.currentRules().single().randomEpisodeKeys)
        store.upsert(1, rule(AutoDownloadMix(3, 0, 2)), shuffleRandom = true)
        assertTrue(store.currentRules().single().randomEpisodeKeys.isEmpty())
        assertEquals(listOf("1|3", "1|4"), refill(store.currentRules().single()).randomEpisodeKeys)
    }

    @Test fun a_new_turn_can_download_an_episode_removed_in_an_earlier_turn() {
        val rule = rule(AutoDownloadMix(randomRewatch = 1)).copy(
            randomHistory = (1..8).map { "1|$it" }, ownedEpisodeKeys = setOf("1|1"),
        )
        val next = refill(rule)
        assertEquals(listOf(1), numbers(plan(next)))
        assertEquals(listOf(1), plan(next).toDownload.map { it.episodeNumber })
    }
}
