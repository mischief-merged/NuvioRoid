package com.nuvio.app.controller

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * True after a keyboard or controller move, until a pointer press.
 *
 * Mouse movement does not clear it. A click does, so the ring follows the keyboard
 * and does not stay behind after a pointer press.
 */
internal object KeyboardFocus {
    var armed by mutableStateOf(false)
        private set

    // Polling threads publish requests; only the main dispatcher updates the draw state.
    private val requested = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        scope.launch { requested.collect { armed = it } }
    }

    fun arm() {
        requested.value = true
    }

    fun disarm() {
        requested.value = false
    }
}
