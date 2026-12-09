package com.nuvio.app.core.memory

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Runs one load per key at a time and gives its result to everyone waiting for that key. A load
 * that came back empty or failed is remembered for [retryFailedAfter], so callers can skip
 * repeating it straight away.
 *
 * The load runs in [scope], not in the caller: a caller that stops waiting does not take the
 * result away from the others.
 */
internal class SharedLoads<K : Any, V : Any>(
    private val scope: CoroutineScope,
    private val retryFailedAfter: Duration,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    failureCapacity: Int = 256,
) {
    private val lock = SynchronizedObject()
    private val running = mutableMapOf<K, Deferred<V?>>()
    private val failedAt = BoundedCache<K, TimeMark>(failureCapacity)

    /** True while a load of [key] that found nothing is too recent to be worth repeating. */
    fun failedRecently(key: K): Boolean =
        failedAt[key]?.let { it.elapsedNow() < retryFailedAfter } == true

    suspend fun load(key: K, block: suspend () -> V?): V? {
        val shared = synchronized(lock) {
            running[key] ?: scope.async {
                val loaded = try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    failedAt[key] = timeSource.markNow()
                    throw failure
                }
                if (loaded == null) failedAt[key] = timeSource.markNow() else failedAt.remove(key)
                loaded
            }.also { started ->
                running[key] = started
                started.invokeOnCompletion {
                    synchronized(lock) { if (running[key] === started) running.remove(key) }
                }
            }
        }
        return shared.await()
    }

    fun clear() {
        failedAt.clear()
    }
}
