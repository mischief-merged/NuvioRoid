package com.nuvio.app.controller

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * True after a keyboard or controller move, until a pointer press.
 *
 * Mouse movement does not clear it. A click does, so the ring follows the keyboard
 * and does not stay behind after a pointer press.
 */
internal object KeyboardFocus {
    var armed by mutableStateOf(false)
        private set

    fun arm() {
        armed = true
    }

    fun disarm() {
        armed = false
    }
}
