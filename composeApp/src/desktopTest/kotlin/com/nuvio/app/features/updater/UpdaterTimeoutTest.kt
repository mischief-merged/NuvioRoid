package com.nuvio.app.features.updater

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class UpdaterTimeoutTest {
    @Test fun `image has no whole transfer deadline while feed keeps a short deadline`() {
        val fixture = UpdaterTransferRunTest()
        val root = Files.createTempDirectory("update-timeout-test-")
        try {
            val (real, url) = fixture.serve(3)
            val deadlines = mutableListOf<Long>()
            val client = real.newBuilder().addInterceptor { chain ->
                deadlines += chain.call().timeout().timeoutNanos()
                chain.proceed(chain.request())
            }.build()
            val transfer = UpdateTransfer(client)
            transfer.download(url, root.resolve("image.dmg")) { _, _ -> }
            transfer.text(url, emptyMap())
            assertEquals(listOf(0L, TimeUnit.SECONDS.toNanos(30)), deadlines)
        } finally {
            fixture.cleanup()
            MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root)
        }
    }
}
