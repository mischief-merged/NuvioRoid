package com.nuvio.app.features.viewingtime

/** Unknown or invalid lengths stay unknown. Positions cannot make the remaining time negative. */
internal fun remainingWatchTimeMs(durationMs: Long?, positionMs: Long = 0L): Long? =
    durationMs?.takeIf { it > 0L }?.let { it - positionMs.coerceIn(0L, it) }

internal fun preferredWatchDurationMs(fileMs: Long?, metadataMs: Long?, progressMs: Long?): Long? =
    sequenceOf(fileMs, metadataMs, progressMs).firstOrNull { it != null && it > 0L }

/** Stable partition: fitting items first, then clearly labelled unknowns, in their original order. */
internal fun <T> finishWithin(items: List<T>, minutes: Int?, remainingMs: (T) -> Long?): List<T> {
    if (minutes == null) return items
    val fitting = mutableListOf<T>()
    val unknown = mutableListOf<T>()
    val limit = minutes * 60_000L
    items.forEach { item ->
        val remaining = remainingMs(item)
        when {
            remaining == null || remaining < 0L -> unknown += item
            remaining <= limit -> fitting += item
        }
    }
    return fitting + unknown
}
