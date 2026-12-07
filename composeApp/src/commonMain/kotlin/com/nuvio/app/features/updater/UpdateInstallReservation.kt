package com.nuvio.app.features.updater

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/** Only short state changes hold this lock; installation and activity never run under it. */
internal object UpdateInstallReservation {
    private val lock = SynchronizedObject()
    private val reserved = MutableStateFlow(false)
    private var exitAllowed = false
    val state = reserved.asStateFlow()
    val isReserved: Boolean get() = reserved.value

    fun tryAcquire(): Boolean = synchronized(lock) {
        if (reserved.value) false else { reserved.value = true; true }
    }
    val blocksQuit: Boolean get() = synchronized(lock) { reserved.value && !exitAllowed }
    fun blockExit() = synchronized(lock) { exitAllowed = false }
    fun allowExit() = synchronized(lock) { exitAllowed = true }
    fun release() = synchronized(lock) { exitAllowed = false; reserved.value = false }
    fun beginActivity(markActive: () -> Unit): Boolean = synchronized(lock) {
        if (reserved.value) false else { markActive(); true }
    }
    suspend fun awaitRelease() { reserved.first { !it } }
}
