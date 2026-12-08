package com.nuvio.app.navigation

import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.window.Window
import com.nuvio.app.core.ui.*
import com.nuvio.app.features.player.desktop.MacosAppMenuBar
import com.nuvio.app.features.player.desktop.NativePlayerBridge
import com.sun.jna.Callback
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.awt.Desktop
import java.awt.Window as AwtWindow
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFrame
import javax.swing.SwingUtilities
import org.junit.Rule
import kotlin.test.*

class ApplicationMenuWiringTest {
    @get:Rule(order = 0) val state = NavigationTestState()
    @get:Rule(order = 1) val compose = createComposeRule()

    @Test fun real_window_menus_follow_shell_gate_player_modal_and_profile_state() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").contains("Mac"))
        org.junit.Assume.assumeFalse(java.awt.GraphicsEnvironment.isHeadless())
        val shown = mutableStateOf(true)
        val shell = mutableStateOf(false)
        val player = mutableStateOf(false)
        val back = mutableStateOf(false)
        val busy = mutableStateOf(false)
        val calls = mutableListOf<DesktopMenuCommand>()
        compose.setContent {
            if (shown.value) Window(onCloseRequest = {}, title = "Menu wiring") {
                if (shell.value) DesktopMenuActionHost({ busy.value }, !player.value, back.value) { calls += it }
                NuvioTheme { MacosAppMenuBar({}, {}, {}, false) }
            }
        }
        try {
            compose.waitUntil(30_000) { menuItem("Downloads") != null }
            compose.waitUntil(30_000) { nativeMenuState().settingsTitle == "Settings…" }
            assertFalse(menuItem("Downloads")!!.isEnabled)
            assertEquals(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_F, java.awt.event.InputEvent.META_DOWN_MASK), menuItem("Search")!!.accelerator)
            assertEquals(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_OPEN_BRACKET, java.awt.event.InputEvent.META_DOWN_MASK), menuItem("Back")!!.accelerator)
            val gate = nativeMenuState()
            assertTrue(gate.automatic, "System menu validation must stay enabled")
            assertFalse(gate.about)
            assertFalse(gate.settings)
            // Reinstalling the real AWT handlers reproduces its later main-queue enable block.
            SwingUtilities.invokeAndWait {
                Desktop.getDesktop().setAboutHandler { SwingUtilities.invokeLater { DesktopMenuActions.invoke(DesktopMenuCommand.About) } }
                Desktop.getDesktop().setPreferencesHandler { SwingUtilities.invokeLater { DesktopMenuActions.invoke(DesktopMenuCommand.Settings) } }
            }
            assertFalse(nativeMenuState().about)
            assertFalse(nativeMenuState().settings)
            compose.runOnIdle { shell.value = true }
            compose.waitUntil(30_000) { menuItem("Downloads")!!.isEnabled && nativeMenuState().settings }
            SwingUtilities.invokeAndWait { menuItem("Downloads")!!.doClick() }
            compose.runOnIdle { assertEquals(listOf(DesktopMenuCommand.Downloads), calls) }
            assertFalse(menuItem("Back")!!.isEnabled)
            compose.runOnIdle { back.value = true }
            compose.waitUntil { menuItem("Back")!!.isEnabled }
            compose.runOnIdle { player.value = true }
            compose.waitUntil { !menuItem("Downloads")!!.isEnabled }
            assertTrue(menuItem("Back")!!.isEnabled)
            compose.runOnIdle { player.value = false; DesktopMenuActions.platformModalOpen = true }
            compose.waitUntil { !nativeMenuState().settings }
            assertFalse(menuItem("Downloads")!!.isEnabled)
            compose.runOnIdle { DesktopMenuActions.platformModalOpen = false; busy.value = true }
            compose.waitUntil { !menuItem("Back")!!.isEnabled }
            compose.runOnIdle { busy.value = false }
            compose.waitUntil(30_000) { nativeMenuState().settings }
            compose.runOnIdle { shell.value = false }
            compose.waitUntil(30_000) { DesktopMenuActions.actions.isEmpty() && !nativeMenuState().settings && !nativeMenuState().about }
        } finally {
            compose.runOnIdle { shown.value = false; DesktopMenuActions.platformModalOpen = false }
        }
    }

    @Test fun real_bridge_preserves_supplementary_characters_in_the_settings_title() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").contains("Mac"))
        org.junit.Assume.assumeFalse(java.awt.GraphicsEnvironment.isHeadless())
        val shown = mutableStateOf(true)
        compose.setContent {
            if (shown.value) Window(onCloseRequest = {}, title = "Menu title") {
                NuvioTheme { MacosAppMenuBar({}, {}, {}, false) }
            }
        }
        try {
            compose.waitUntil(30_000) { nativeMenuState().settingsTitle == "Settings…" }
            NativePlayerBridge.ensureLoaded()
            NativePlayerBridge.updateApplicationMenu("Settings \uD83C\uDFAC", false, false)
            compose.waitUntil(30_000) { nativeMenuState().settingsTitle == "Settings \uD83C\uDFAC" }
            assertEquals("Settings \uD83C\uDFAC", nativeMenuState().settingsTitle)
        } finally {
            try {
                NativePlayerBridge.updateApplicationMenu("Settings…", false, false)
                compose.waitUntil(30_000) { nativeMenuState().settingsTitle == "Settings…" }
            } finally {
                compose.runOnIdle { shown.value = false }
            }
        }
    }
}

private fun menuItem(label: String): javax.swing.JMenuItem? {
    var result: javax.swing.JMenuItem? = null
    val read = {
        AwtWindow.getWindows().filterIsInstance<JFrame>().filter { it.isDisplayable }.forEach { frame ->
            frame.jMenuBar?.let { bar ->
                (0 until bar.menuCount).mapNotNull { bar.getMenu(it) }.forEach { menu ->
                    (0 until menu.itemCount).mapNotNull { menu.getItem(it) }.firstOrNull { it.text == label }?.let { result = it }
                }
            }
        }
    }
    if (SwingUtilities.isEventDispatchThread()) read() else SwingUtilities.invokeAndWait(read)
    return result
}

private data class NativeMenuState(val automatic: Boolean, val about: Boolean, val settings: Boolean, val settingsTitle: String)
internal interface MainQueueCall : Callback { fun invoke(context: Pointer?) }
private val objc by lazy { NativeLibrary.getInstance("objc") }
private val system by lazy { NativeLibrary.getInstance("System") }
private fun selector(name: String): Pointer = objc.getFunction("sel_registerName").invokePointer(arrayOf(name))
private fun send(target: Pointer?, name: String, vararg args: Any?): Pointer? =
    objc.getFunction("objc_msgSend").invokePointer(arrayOf(target, selector(name), *args))
private fun flag(target: Pointer?, name: String): Boolean =
    objc.getFunction("objc_msgSend").invokeInt(arrayOf(target, selector(name))) != 0
private fun string(target: Pointer?): String = send(target, "UTF8String")?.getString(0, "UTF-8") ?: ""
internal fun applicationMainQueue(): Pointer = system.getGlobalVariableAddress("_dispatch_main_q")

private fun nativeMenuState(): NativeMenuState {
    val result = AtomicReference<NativeMenuState>()
    val failure = AtomicReference<Throwable>()
    val callback = object : MainQueueCall {
        override fun invoke(context: Pointer?) {
            try {
                val appClass = objc.getFunction("objc_getClass").invokePointer(arrayOf("NSApplication"))
                val app = send(appClass, "sharedApplication")
                val main = send(app, "mainMenu")
                val application = send(main, "itemAtIndex:", 0L)
                val menu = send(application, "submenu")
                send(menu, "update")
                val items = send(menu, "itemArray")
                val count = objc.getFunction("objc_msgSend").invokeLong(arrayOf(items, selector("count")))
                val about = send(menu, "itemAtIndex:", 0L)
                var settings: Pointer? = null
                for (i in 0 until count) {
                    val item = send(items, "objectAtIndex:", i)
                    if (string(send(item, "keyEquivalent")) == ",") settings = item
                }
                result.set(NativeMenuState(flag(menu, "autoenablesItems"), flag(about, "isEnabled"),
                    flag(settings, "isEnabled"), string(send(settings, "title"))))
            } catch (error: Throwable) { failure.set(error) }
        }
    }
    val queue = applicationMainQueue()
    system.getFunction("dispatch_sync_f").invokeVoid(arrayOf(queue, null, callback))
    failure.get()?.let { throw it }
    return result.get()
}
