package com.nuvio.app.navigation

import com.nuvio.app.core.ui.dispatchDesktopMenuBack
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.core.ui.DesktopMenuActions
import com.nuvio.app.core.ui.DesktopMenuCommand
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.routeProfileSelection
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.After

class DesktopMenuTest {
    @After fun clear() { DesktopMenuActions.actions = emptyMap(); DesktopMenuActions.isProfileSwitching = { false }; DesktopMenuActions.platformModalOpen = false; DesktopMenuActions.spatialModalOpen = false; DesktopMenuActions.localBack = false; DesktopMenuActions.profileSwitching = false; DesktopMenuActions.shellAvailable = false; DesktopMenuActions.canGoBack = false }

    @Test fun back_closes_a_spatial_modal_before_navigating() {
        val token = Any()
        var dismissed = 0
        var navigated = 0
        ControllerFocusEngine.pushModalOverlay(token) { dismissed++; true }
        try {
            dispatchDesktopMenuBack { navigated++ }
            assertEquals(1, dismissed)
            assertEquals(0, navigated)
        } finally {
            ControllerFocusEngine.popModalOverlay(token)
        }
    }

    @Test fun disabled_actions_are_checked_again_when_invoked() {
        var count = 0
        DesktopMenuActions.actions = mapOf(DesktopMenuCommand.Downloads to { count++ })
        DesktopMenuActions.shellAvailable = true
        DesktopMenuActions.invoke(DesktopMenuCommand.Downloads)
        DesktopMenuActions.platformModalOpen = true
        DesktopMenuActions.invoke(DesktopMenuCommand.Downloads)
        DesktopMenuActions.platformModalOpen = false
        DesktopMenuActions.actions = emptyMap()
        DesktopMenuActions.invoke(DesktopMenuCommand.Downloads)
        assertEquals(1, count)
    }

    @Test fun a_profile_switch_blocks_navigation_again_at_invocation_time() {
        var changingProfile = false
        var calls = 0
        DesktopMenuActions.isProfileSwitching = { changingProfile }
        DesktopMenuActions.actions = DesktopMenuCommand.entries.associateWith { { calls += 1 } }
        DesktopMenuActions.shellAvailable = true
        DesktopMenuActions.canGoBack = true
        changingProfile = true
        DesktopMenuCommand.entries.forEach { command ->
            assertFalse(DesktopMenuActions.enabled(command))
            DesktopMenuActions.invoke(command)
        }
        assertEquals(0, calls)
        changingProfile = false
        DesktopMenuCommand.entries.forEach { DesktopMenuActions.invoke(it) }
        assertEquals(DesktopMenuCommand.entries.size, calls)
    }

    @Test fun a_locked_profile_still_requires_its_pin() {
        var asked = 0
        var selected = 0
        routeProfileSelection(
            profile = NuvioProfile(profileIndex = 2, name = "Family", pinEnabled = true),
            isEditMode = false, activeProfileIndex = 1,
            onEditProfile = {}, onActiveProfileSelected = {},
            onPinRequired = { asked++ }, onProfileSelected = { selected++ },
        )
        assertEquals(1, asked)
        assertEquals(0, selected)
    }

    @Test fun the_native_app_menu_keeps_system_actions_and_updates_title_and_enabled_states() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        val app = listOf(File("."), File("composeApp")).first { File(it, "src/desktopTest/native/NavigationMenuProbe.mm").isFile }
        val binary = Files.createTempFile("navigation-menu-", "").toFile().apply { deleteOnExit() }
        val compile = ProcessBuilder("xcrun", "clang++", "-std=c++17", "-fobjc-arc",
            File(app, "src/desktopTest/native/NavigationMenuProbe.mm").absolutePath,
            "-framework", "Cocoa", "-o", binary.absolutePath).redirectErrorStream(true).start()
        val compileLog = compile.inputStream.bufferedReader().readText()
        assertTrue(compile.waitFor(60, TimeUnit.SECONDS), compileLog)
        assertEquals(0, compile.exitValue(), compileLog)
        val run = ProcessBuilder(binary.absolutePath).redirectErrorStream(true).start()
        val output = run.inputStream.bufferedReader().readText()
        assertTrue(run.waitFor(60, TimeUnit.SECONDS), output)
        assertEquals(0, run.exitValue(), output)
        assertTrue(output.contains("menu checks passed"), output)
    }
}
