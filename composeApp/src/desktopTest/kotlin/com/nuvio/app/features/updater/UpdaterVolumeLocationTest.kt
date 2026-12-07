package com.nuvio.app.features.updater

import java.io.IOException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UpdaterVolumeLocationTest {
    @Test fun `ordinary external volumes are accepted after consulting the system`() {
        for (volume in listOf("External Drive", "Network Share", "Memory Card")) {
            val app = Path.of("/Volumes", volume, "Applications", "NuvioRoid.app")
            val queried = mutableListOf<Path>()
            MacOsUpdateInstaller.requireInstalledVolume(app) { path -> queried.add(path); false }
            assertEquals(listOf(app), queried)
        }
    }

    @Test fun `disk images are refused with guidance regardless of mount folder`() {
        for (app in listOf(Path.of("/Volumes/Update/NuvioRoid.app"), Path.of("/private/tmp/custom-mount/NuvioRoid.app"))) {
            val queried = mutableListOf<Path>()
            val error = assertFailsWith<UpdateInstallException> {
                MacOsUpdateInstaller.requireInstalledVolume(app) { path -> queried.add(path); true }
            }
            assertEquals(listOf(app), queried)
            assertTrue(error.message!!.contains("disk image"))
            assertTrue(error.message!!.contains("The installed app was left unchanged."))
        }
    }

    @Test fun `unknown volume state is refused without guessing from the path`() {
        val unavailable = IOException("volume information unavailable")
        val error = assertFailsWith<IOException> {
            MacOsUpdateInstaller.requireInstalledVolume(Path.of("/Volumes/External/NuvioRoid.app")) { throw unavailable }
        }
        assertSame(unavailable, error)
    }
}
