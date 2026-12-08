package com.nuvio.app.features.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Commands the player understands from non-pointer input (keyboard arrows, gamepad).
 *
 * The desktop key dispatcher and the spatial focus engine both live outside the player composable,
 * so the active player registers itself here while it is on screen. Keyboard and controller input
 * then drive playback instead of moving focus around the invisible app shell behind the player.
 */
internal enum class PlayerCommand {
    SeekBack,
    SeekForward,
    VolumeUp,
    VolumeDown,
    TogglePlayback,
    ToggleChrome,
    Back,
    Subtitles,
    Audio,
    Episodes,
    Sources,
    NativeModalUp,
    NativeModalDown,
    NativeModalLeft,
    NativeModalRight,
    NativeModalSelect,
    ReplayWithCaptions,
}

internal object PlayerControllerBridge {
    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var handler: ((PlayerCommand) -> Boolean)? = null

    @Volatile
    private var overlayOpenCheck: (() -> Boolean)? = null

    @Volatile
    private var commandAvailable: ((PlayerCommand) -> Boolean)? = null

    fun register(
        scope: CoroutineScope?,
        handler: ((PlayerCommand) -> Boolean)?,
        isOverlayOpen: (() -> Boolean)? = null,
        canHandleCommand: ((PlayerCommand) -> Boolean)? = null,
    ) {
        this.scope = scope
        this.handler = handler
        this.overlayOpenCheck = isOverlayOpen
        this.commandAvailable = canHandleCommand
    }

    /** True while the active player has an open modal, dialog, or side panel that owns input focus. */
    fun isOverlayOpen(): Boolean = overlayOpenCheck?.invoke() == true

    /**
     * Dispatches a command to the player. Gamepad input arrives on the polling thread, so the
     * command is always executed on the composition's dispatcher; the caller only needs to know
     * that an active player took it.
     */
    fun dispatch(command: PlayerCommand): Boolean {
        val current = handler ?: return false
        if (commandAvailable?.invoke(command) == false) return false
        val currentScope = scope
        if (currentScope == null) {
            return runCatching { current(command) }.getOrDefault(false)
        }
        currentScope.launch { current(command) }
        return true
    }
}
