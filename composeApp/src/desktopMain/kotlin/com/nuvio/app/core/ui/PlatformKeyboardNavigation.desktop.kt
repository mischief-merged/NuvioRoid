package com.nuvio.app.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import com.nuvio.app.controller.ControllerDirection
import com.nuvio.app.controller.ControllerEvent
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.KeyboardFocus
import com.nuvio.app.controller.ControllerScreenType
import com.nuvio.app.controller.DesktopControllerInput
import com.nuvio.app.controller.XboxButton
import com.nuvio.app.controller.audio.ControllerSoundPlayer
import com.nuvio.app.controller.audio.DesktopControllerSound
import com.nuvio.app.controller.rememberIsControllerNavigationActive
import com.nuvio.app.features.player.PlayerCommand
import com.nuvio.app.features.player.PlayerControllerBridge
import com.nuvio.app.features.player.desktop.DesktopHostOs
import java.awt.AWTEvent
import java.awt.Component
import java.awt.Cursor
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import kotlinx.coroutines.delay

/**
 * Route generation whose screen already received a seeded Compose focus. Compose keeps previous
 * NavDisplay entries composed but unplaced, so focus can be parked on a screen the user has already
 * left; a directional move from there fails and the incoming screen never receives focus.
 */
private var seededComposeRouteGeneration = -1

/** Seeds the incoming screen exactly once per route change and moves focus as requested. */
private fun FocusManager.seedRouteFocusIfNeeded(): Boolean {
    val generation = ControllerFocusEngine.routeGeneration.value
    if (seededComposeRouteGeneration == generation) return false
    seededComposeRouteGeneration = generation
    clearFocus(force = true)
    return moveFocus(FocusDirection.Next)
}

/**
 * Resolves the AWT component that actually receives Compose key input.
 *
 * Compose registers its key listener on the Skia content component inside the app window, not on
 * the window itself. When the window is not the OS focus owner (a controller does not require
 * window focus) [KeyboardFocusManager.getFocusOwner] is null or points elsewhere, so the synthetic
 * Enter must be delivered to that content component directly.
 */
private fun resolveComposeInputComponent(): java.awt.Component? {
    val focusManager = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
    focusManager.focusOwner?.let { return it }

    val window = java.awt.Window.getWindows().lastOrNull { it.isShowing && it.isActive && it.isFocusableWindow }
        ?: java.awt.Window.getWindows().lastOrNull { it.isShowing && it.isFocusableWindow }
        ?: return null

    fun deepestKeyTarget(component: java.awt.Component): java.awt.Component? {
        if (component is java.awt.Container) {
            component.components.forEach { child ->
                deepestKeyTarget(child)?.let { return it }
            }
        }
        return component.takeIf { it.isVisible && it.isFocusable && it.keyListeners.isNotEmpty() }
    }

    return deepestKeyTarget(window) ?: window
}

/**
 * Replays a gamepad A press as a real Enter key event, which is what Compose's clickable/button
 * keyboard handling listens for. This mirrors the keyboard path exactly, so text fields keep
 * consuming Enter themselves.
 */
private fun replayEnterAsKeyEvent() {
    val focusManager = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
    val target = resolveComposeInputComponent() ?: return
    target.requestFocusInWindow()
    val timestamp = System.currentTimeMillis()
    javax.swing.SwingUtilities.invokeLater {
        focusManager.redispatchEvent(
            target,
            KeyEvent(target, KeyEvent.KEY_PRESSED, timestamp, 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED),
        )
        focusManager.redispatchEvent(
            target,
            KeyEvent(target, KeyEvent.KEY_RELEASED, timestamp, 0, KeyEvent.VK_ENTER, KeyEvent.CHAR_UNDEFINED),
        )
    }
}

/**
 * Activates the Compose-focused control by replaying the gamepad A press as a real Enter key, which
 * is what Compose's clickable/button keyboard handling listens for. Compose's own focus keeps the
 * current item selected, so nothing is re-seeded here (that would move the user's focus).
 */
private fun FocusManager.activateSpatialFocus() {
    replayEnterAsKeyEvent()
}

/** Moves Compose focus for screens that are not instrumented with controllerFocusable. */
private fun FocusManager.moveSpatialFocus(direction: ControllerDirection): Boolean {
    val composeDirection = when (direction) {
        ControllerDirection.Left -> FocusDirection.Left
        ControllerDirection.Right -> FocusDirection.Right
        ControllerDirection.Up -> FocusDirection.Up
        ControllerDirection.Down -> FocusDirection.Down
    }
    if (moveFocus(composeDirection)) return true

    // Nothing holds Compose focus (e.g. the spatial ring was cleared when a Compose-driven route
    // or popup opened): seed a target immediately, even if this route was already seeded once.
    val hasActiveFocus = if (ComposePopupFocus.active != null) {
        ComposePopupFocus.hasActiveFocus
    } else {
        com.nuvio.app.core.ui.FocusPresence.hasAnyFocus
    }
    if (!hasActiveFocus) {
        clearFocus(force = true)
        if (moveFocus(FocusDirection.Next)) {
            return moveFocus(composeDirection)
        }
    }

    // Seed the incoming screen once per route change, then apply the requested move so the first
    // arrow press reacts instead of being swallowed (previously users had to press Tab).
    if (seedRouteFocusIfNeeded()) {
        return moveFocus(composeDirection)
    }
    return false
}

private val blankCursor: Cursor by lazy {
    val transparent = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    Toolkit.getDefaultToolkit().createCustomCursor(transparent, Point(0, 0), "nuvio-blank")
}

internal fun hideNavigationCursor(components: Collection<Component>, hidden: Cursor): () -> Unit {
    val previous = components.associateWith { component ->
        component.cursor.takeIf { component.isCursorSet && it.type != Cursor.HAND_CURSOR }
    }
    previous.keys.forEach { it.cursor = hidden }
    return {
        previous.forEach { (component, cursor) ->
            if (component.cursor === hidden) component.cursor = cursor
        }
    }
}

internal fun MouseEvent.isPointerInput(initialPosition: Point?): Boolean = when (id) {
    MouseEvent.MOUSE_MOVED -> locationOnScreen != initialPosition
    MouseEvent.MOUSE_DRAGGED, MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_WHEEL -> true
    else -> false
}

private fun releasePointerHover(pointer: Point) {
    val queue = Toolkit.getDefaultToolkit().systemEventQueue
    Window.getWindows().filter { it.isShowing }.forEach { window ->
        val target = deepestMouseTarget(window) ?: return@forEach
        val point = Point(pointer)
        javax.swing.SwingUtilities.convertPointFromScreen(point, target)
        queue.postEvent(
            MouseEvent(target, MouseEvent.MOUSE_EXITED, System.currentTimeMillis(), 0, point.x, point.y, 0, false),
        )
    }
}

private fun deepestMouseTarget(component: java.awt.Component): java.awt.Component? {
    if (component is java.awt.Container) {
        component.components.forEach { child ->
            deepestMouseTarget(child)?.let { return it }
        }
    }
    return component.takeIf { it.isVisible && it.mouseMotionListeners.isNotEmpty() }
}

internal fun KeyEvent.navigationShortcut(mac: Boolean): XboxButton? {
    if (isAltDown || isAltGraphDown) return null
    if (isControlDown && keyCode == KeyEvent.VK_TAB) return if (isShiftDown) XboxButton.LB else XboxButton.RB
    if (!isShiftDown && (isControlDown || mac && isMetaDown)) {
        if (keyCode == KeyEvent.VK_K) return XboxButton.Y
        if (keyCode == KeyEvent.VK_B) return XboxButton.Menu
    }
    if (keyCode == KeyEvent.VK_CONTEXT_MENU || (isShiftDown && keyCode == KeyEvent.VK_F10)) {
        if (component?.inputMethodRequests != null || ControllerFocusEngine.focusedNodeSnapshot.value?.isTextInput == true) return null
        return XboxButton.X
    }
    return null
}

@Composable
actual fun PlatformKeyboardNavigationHost() {
    val focusManager = LocalFocusManager.current
    // Popups and modal sheets own their own focus manager; arrows must move focus inside them.
    val activeFocusManager = { ComposePopupFocus.active ?: focusManager }

    DesktopKeyboardShortcutHost()

    // Controller polling + navigation feedback sounds. DesktopControllerInput normalises XInput
    // (Windows) and SDL2 (Linux/macOS) into the same spatial-engine events.
    DisposableEffect(Unit) {
        DesktopControllerSound.install()
        DesktopControllerInput.start()
        onDispose {
            DesktopControllerInput.stop()
            DesktopControllerSound.uninstall()
        }
    }

    // Movement restores the cursor; a press releases keyboard selection immediately. Keyboard
    // selection, its ring and Enter stay together until a press releases them.
    DisposableEffect(Unit) {
        val listener = AWTEventListener { event: AWTEvent ->
            if (event is MouseEvent) {
                when (event.id) {
                    MouseEvent.MOUSE_PRESSED -> {
                        ControllerManager.forceDeactivateController()
                    }
                    MouseEvent.MOUSE_MOVED,
                    MouseEvent.MOUSE_DRAGGED,
                    MouseEvent.MOUSE_WHEEL,
                    -> ControllerManager.notifyPointerMovement()
                }
            }
        }
        Toolkit.getDefaultToolkit().addAWTEventListener(
            listener,
            AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK,
        )
        onDispose { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
    }

    // Compose-driven routes (settings leaves, details) start with no focus target, which left
    // Return dead and Esc/Tab jumping to the sidebar. Seed a focus target once the route settles.
    LaunchedEffect(Unit) {
        ControllerFocusEngine.routeGeneration.collect {
            delay(180)
            if (ControllerFocusEngine.isModalOverlayActive) return@collect
            if (ControllerFocusEngine.hasInteractiveContent) return@collect
            if (FocusPresence.hasAnyFocus) return@collect
            focusManager.clearFocus(force = true)
            if (!ContentEntry.request()) focusManager.moveFocus(FocusDirection.Next)
        }
    }

    // Cursor visibility follows the last input independently of the armed keyboard selection.
    // Hiding keeps the hand cursor of links, and showing again restores each window's own cursor.
    val navigationCursorHidden by ControllerManager.isNavigationCursorHidden.collectAsState()
    DisposableEffect(navigationCursorHidden) {
        if (!navigationCursorHidden) return@DisposableEffect onDispose {}
        val pointer = runCatching { java.awt.MouseInfo.getPointerInfo()?.location }.getOrNull()
        val windows = Window.getWindows().filter { it.isShowing && it.isFocusableWindow }
        val components = windows + listOfNotNull(resolveComposeInputComponent())
        // A headless toolkit has no cursor to hide and cannot make one.
        val restore: () -> Unit = if (components.isEmpty() || java.awt.GraphicsEnvironment.isHeadless()) {
            {}
        } else {
            hideNavigationCursor(components, blankCursor)
        }
        pointer?.let(::releasePointerHover)
        onDispose { restore() }
    }

    // Gamepad events the spatial engine cannot consume (profile picker, details, streams, settings,
    // player) are bridged into Compose focus so the controller behaves like the keyboard there.
    LaunchedEffect(focusManager) {
        ControllerManager.unhandledEvents.collect { event ->
            when (event) {
                is ControllerEvent.Navigate -> {
                    ControllerManager.notifyNavigationInput()
                    // Never fall back to the underlying page's FocusManager while an in-window
                    // modal overlay without its own popup focus owner is open.
                    if (ControllerFocusEngine.isModalOverlayActive && ComposePopupFocus.active == null) {
                        return@collect
                    }
                    val padMoved = activeFocusManager().moveSpatialFocus(event.direction)
                    if (padMoved) {
                        ControllerFocusEngine.yieldFocusToCompose()
                        ControllerSoundPlayer.playNavigate()
                    } else if (
                        !ControllerFocusEngine.isModalOverlayActive &&
                        (event.direction == ControllerDirection.Up || event.direction == ControllerDirection.Down)
                    ) {
                        ControllerFocusEngine.scrollActivePage(down = event.direction == ControllerDirection.Down)
                    }
                }
                is ControllerEvent.ButtonPressed -> when (event.button) {
                    XboxButton.A -> {
                        ControllerSoundPlayer.playSelect()
                        activeFocusManager().activateSpatialFocus()
                    }
                    // The engine routes B to registered global back handlers; when a screen does not
                    // register one, fall back to the same navigation back used by the Escape key.
                    XboxButton.B -> {
                        ControllerSoundPlayer.playBack()
                        DesktopEscapeShortcut.dispatchBack()
                    }
                    else -> Unit
                }
                else -> Unit
            }
        }
    }

    DisposableEffect(Unit) {
        val dispatcher = java.awt.KeyEventDispatcher { event: KeyEvent ->
            if (event.id != KeyEvent.KEY_PRESSED) return@KeyEventDispatcher false

            val isPlayerActive =
                ControllerManager.screenContext.value.screenType == ControllerScreenType.Player
            val isPlayerPlaybackControlsActive =
                isPlayerActive &&
                    !PlayerControllerBridge.isOverlayOpen() &&
                    !DesktopEscapeShortcut.hasOpenModal()

            // Inside the player the arrows and space/enter are playback controls, except while a
            // player modal or side panel owns focus.
            if (isPlayerPlaybackControlsActive) {
                if (event.keyCode == KeyEvent.VK_SPACE || event.keyCode == KeyEvent.VK_ENTER) {
                    if (PlayerControllerBridge.dispatch(PlayerCommand.TogglePlayback)) {
                        return@KeyEventDispatcher true
                    }
                }
                if (
                    event.keyCode == KeyEvent.VK_R &&
                    !event.isShiftDown &&
                    !event.isControlDown &&
                    !event.isMetaDown &&
                    !event.isAltDown
                ) {
                    if (PlayerControllerBridge.dispatch(PlayerCommand.ReplayWithCaptions)) {
                        return@KeyEventDispatcher true
                    }
                }
            }

            // Keyboard equivalents of the controller hint-bar actions. They mirror the gamepad
            // handlers (Y=Search, LB/RB=Tabs, Menu=Navigation, X=Options) and are ignored inside
            // the player or while a modal sheet/dialog/overlay owns input.
            if (
                !isPlayerActive &&
                !ControllerFocusEngine.isModalOverlayActive &&
                !DesktopEscapeShortcut.hasOpenModal()
            ) {
                val shortcut = event.navigationShortcut(DesktopHostOs.current == DesktopHostOs.MACOS)
                if (shortcut != null && ControllerManager.dispatchKeyboardShortcut(shortcut)) {
                    return@KeyEventDispatcher true
                }
            }

            // Enter activates the spatially focused item. Fall through to Compose when the engine
            // has nothing registered, so regular buttons keep their native Enter handling.
            if (event.keyCode == KeyEvent.VK_ENTER) {
                if (event.component?.inputMethodRequests != null) return@KeyEventDispatcher false
                return@KeyEventDispatcher ControllerManager.dispatchKeyboardSelect()
            }

            if (event.keyCode == KeyEvent.VK_TAB) {
                // Only hand focus traversal to Compose when no modal overlay is open, or when the
                // active modal popup has registered its own FocusManager in ComposePopupFocus.
                // Otherwise (an in-window spatial overlay), keep focus confined inside the overlay.
                if (!ControllerFocusEngine.isModalOverlayActive || ComposePopupFocus.active != null) {
                    ControllerFocusEngine.yieldFocusToCompose()
                    ControllerManager.notifyNavigationInput()
                    return@KeyEventDispatcher false
                }
                return@KeyEventDispatcher true
            }

            val direction = when (event.keyCode) {
                KeyEvent.VK_LEFT -> ControllerDirection.Left
                KeyEvent.VK_RIGHT -> ControllerDirection.Right
                KeyEvent.VK_UP -> ControllerDirection.Up
                KeyEvent.VK_DOWN -> ControllerDirection.Down
                else -> return@KeyEventDispatcher false
            }

            // Text being edited keeps its caret keys and modified arrows.
            val horizontal = direction == ControllerDirection.Left || direction == ControllerDirection.Right
            if ((horizontal || event.modifiersEx != 0) && event.component?.inputMethodRequests != null) {
                return@KeyEventDispatcher false
            }

            if (isPlayerPlaybackControlsActive) {
                val command = when (direction) {
                    ControllerDirection.Left -> PlayerCommand.SeekBack
                    ControllerDirection.Right -> PlayerCommand.SeekForward
                    ControllerDirection.Up -> PlayerCommand.VolumeUp
                    ControllerDirection.Down -> PlayerCommand.VolumeDown
                }
                if (PlayerControllerBridge.dispatch(command)) {
                    ControllerManager.notifyNavigationInput()
                    ControllerSoundPlayer.playNavigate()
                    return@KeyEventDispatcher true
                }
            }

            // The spatial engine drives instrumented screens (home shelves, catalog grids, sidebar).
            if (ControllerManager.dispatchKeyboardNavigation(direction)) {
                if (event.component?.inputMethodRequests != null && ControllerFocusEngine.focusedNodeSnapshot.value?.isTextInput == false) {
                    activeFocusManager().clearFocus()
                }
                return@KeyEventDispatcher true
            }

            // While an in-window modal overlay without its own popup FocusManager is open, keep
            // edge arrows confined to the overlay instead of moving focus on the page underneath.
            if (ControllerFocusEngine.isModalOverlayActive && ComposePopupFocus.active == null) {
                return@KeyEventDispatcher true
            }

            // Screens without engine nodes (details, streams, settings, player) use Compose's own
            // directional focus search. When focus cannot move further but the page has more
            // content, scroll it a page so navigation keeps going to the end of the list.
            ControllerManager.notifyNavigationInput()
            if (activeFocusManager().moveSpatialFocus(direction)) {
                ControllerFocusEngine.yieldFocusToCompose()
                ControllerSoundPlayer.playNavigate()
            } else if (
                !ControllerFocusEngine.isModalOverlayActive &&
                (direction == ControllerDirection.Up || direction == ControllerDirection.Down)
            ) {
                ControllerFocusEngine.scrollActivePage(down = direction == ControllerDirection.Down)
            }
            true
        }
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
            .addKeyEventDispatcher(dispatcher)
        onDispose {
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(dispatcher)
        }
    }
}
