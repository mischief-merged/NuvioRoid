package com.nuvio.app.features.updater

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterTestPathsTest {
    private val root = Files.createTempDirectory("update-path-guard-").toRealPath()
    @AfterTest fun cleanup() { MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root) }

    @Test fun `computed deletes moves and walks cannot escape their temporary fixture root`() {
        val fixture = root.resolve("fixture").createDirectories()
        val nested = fixture.resolve("nested").createDirectories()
        val outside = root.resolve("keep").createDirectories()
        Files.writeString(outside.resolve("marker"), "keep")
        Files.createSymbolicLink(fixture.resolve("escape"), outside)
        for (path in listOf(Path.of(""), Path.of("."), Path.of(".."), fixture,
            fixture.resolve("."), fixture.resolve(".."), nested.resolve("../.."),
            nested.resolve("../../keep/marker"), fixture.resolve("escape/marker"))) {
            assertFailsWith<IllegalArgumentException>(path.toString()) { checkedUpdaterTestPath(path, fixture) }
            cleanUpdaterTestFixture(path, fixture)
        }
        assertEquals("keep", Files.readString(outside.resolve("marker")))
        assertTrue(Files.exists(fixture))
        assertFailsWith<IllegalArgumentException> { checkedUpdaterTestDestination(fixture.resolve("escape/new"), fixture) }
        assertFailsWith<IllegalArgumentException> { checkedUpdaterTestDestination(fixture.resolve("escape"), fixture) }
        assertEquals(nested.resolve("new"), checkedUpdaterTestDestination(nested.resolve("new"), fixture))
    }

    @Test fun `cleanup unlinks a final symbolic link without walking its target`() {
        val fixture = root.resolve("fixture").createDirectories()
        val outside = root.resolve("keep").createDirectories()
        Files.writeString(outside.resolve("marker"), "keep")
        val link = fixture.resolve("link")
        Files.createSymbolicLink(link, outside)
        cleanUpdaterTestFixture(link, fixture)
        cleanUpdaterTestFixture(link, fixture)
        assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", Files.readString(outside.resolve("marker")))
    }
}
