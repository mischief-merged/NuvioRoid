package com.nuvio.app.navigation

import com.nuvio.app.features.player.desktop.applicationDesktop
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

class NavigationMenuTextTest {
    private external fun roundTrip(title: String): String?

    @Test fun the_graphical_menu_probe_resolves_the_exported_main_queue() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").contains("Mac"))
        assertTrue(com.sun.jna.Pointer.nativeValue(applicationMainQueue()) != 0L)
    }

    @Test fun unsupported_desktops_do_not_request_a_desktop_instance() {
        assertNull(applicationDesktop(supported = { false }, desktop = { error("A desktop was requested") }))
    }

    @Test fun menu_titles_round_trip_through_the_production_jni_conversion() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").contains("Mac"))
        val source = listOf(File("src/desktopTest/native/NavigationMenuTextProbe.mm"),
            File("composeApp/src/desktopTest/native/NavigationMenuTextProbe.mm")).first { it.isFile }
        val binary = Files.createTempFile("navigation-text-", ".dylib").toFile().apply { deleteOnExit() }
        val include = File(System.getProperty("java.home"), "include")
        val compile = ProcessBuilder("xcrun", "clang++", "-std=c++17", "-fobjc-arc", "-dynamiclib",
            "-I${include.absolutePath}", "-I${File(include, "darwin").absolutePath}", source.absolutePath,
            "-framework", "Foundation", "-o", binary.absolutePath).redirectErrorStream(true).start()
        assertTrue(compile.waitFor(60, TimeUnit.SECONDS))
        val output = compile.inputStream.bufferedReader().readText()
        assertEquals(0, compile.exitValue(), output)
        System.load(binary.absolutePath)
        listOf("Settings…", "Settings \uD83C\uDFAC", "A\u0000B", "").forEach { title ->
            assertEquals(title, roundTrip(title))
        }
    }
}
