package com.nuvio.app.features.player.desktop

import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val failNativeCreate: NativePlayerCreate = { _, _, _, _, _, _, _, _, _, _, _, _ ->
    error("native create must not run in lifecycle unit tests")
}

class NativePlayerControllerTeardownTest {
    @Test
    fun completesNavigationOnlyAfterNativeHandleIsDisposed() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val released = CountDownLatch(1)
        val host = NativePlayerHost()
        val controller = NativePlayerController(
            host = host,
            nativeCreate = failNativeCreate,
            nativeDispose = { handle -> events += "disposed-$handle" },
        )
        controller.assignNativeHandleForTest(42L)

        controller.releaseBeforeNavigation {
            events += "released"
            released.countDown()
        }

        assertTrue(released.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("disposed-42", "released"), events.toList())
    }

    @Test
    fun releaseInvalidatesPendingAttachBeforeItsNativeCreateCanPublish() {
        val host = NativePlayerHost()
        val controller = NativePlayerController(host = host, nativeCreate = failNativeCreate, nativeDispose = {})

        controller.attach(
            sourceUrl = "https://example.invalid/video.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )

        assertNotNull(host.onPeerReady)
        assertNotNull(controller.pendingSourceForTest())

        controller.releaseBeforeNavigation {}

        assertNull(host.onPeerReady)
        assertNull(controller.pendingSourceForTest())
    }

    @Test
    fun sourceGapsDisposeSuccessfulSupersededCreatesBeforeReplacementPublication() {
        val sourceA = "https://example.invalid/a.mp4"
        val sourceB = "https://example.invalid/b.mp4"
        val createAStarted = CountDownLatch(1)
        val allowCreateA = CountDownLatch(1)
        val createBStarted = CountDownLatch(1)
        val allowCreateB = CountDownLatch(1)
        val disposedA = CountDownLatch(1)
        val disposedB = CountDownLatch(1)
        val createdSources = Collections.synchronizedList(mutableListOf<String>())
        val resumeRequests = Collections.synchronizedList(mutableListOf<Pair<Long, Float>>())
        val disposedHandles = Collections.synchronizedList(mutableListOf<Long>())
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, source, _, _, _, positionMs, fraction, _, _, _, _, _ ->
                createdSources += source
                resumeRequests += positionMs to fraction
                when (source) {
                    sourceA -> {
                        createAStarted.countDown()
                        allowCreateA.await()
                        41L
                    }
                    sourceB -> {
                        createBStarted.countDown()
                        allowCreateB.await()
                        42L
                    }
                    else -> error("unexpected source: $source")
                }
            },
            nativeDispose = { handle ->
                disposedHandles += handle
                when (handle) {
                    41L -> disposedA.countDown()
                    42L -> disposedB.countDown()
                    else -> error("unexpected handle: $handle")
                }
            },
            isHostDisplayable = { true },
            resolveHostView = { 1L },
        )

        controller.attach(
            sourceUrl = sourceA,
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            initialProgressFraction = 0.4f,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        assertTrue(createAStarted.await(2, TimeUnit.SECONDS))

        controller.dispose()
        controller.attach(
            sourceUrl = sourceB,
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 20_000L,
            initialProgressFraction = 0.75f,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )

        allowCreateA.countDown()
        assertTrue(disposedA.await(2, TimeUnit.SECONDS))
        assertTrue(createBStarted.await(2, TimeUnit.SECONDS))

        controller.dispose()
        allowCreateB.countDown()
        assertTrue(disposedB.await(2, TimeUnit.SECONDS))
        SwingUtilities.invokeAndWait {}

        assertEquals(listOf(sourceA, sourceB), createdSources.toList())
        assertEquals(listOf(0L to 0.4f, 20_000L to 0f), resumeRequests.toList())
        assertEquals(listOf(41L, 42L), disposedHandles.toList())
        assertNull(controller.pendingSourceForTest())
    }

    @Test
    fun timedOutCreateWaitCannotReportAfterCapturedWorkerFinishesAndNewCreateStarts() {
        val oldCreateStarted = CountDownLatch(1)
        val allowOldCreate = CountDownLatch(1)
        val blockEdt = CountDownLatch(1)
        val allowEdt = CountDownLatch(1)
        val createWaitCompleted = CountDownLatch(1)
        val newCreateStarted = CountDownLatch(1)
        val allowNewCreate = CountDownLatch(1)
        val errors = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {},
            isHostDisplayable = { true },
            resolveHostView = { error("host resolution must remain deferred") },
            createWaitTimeoutMs = 50L,
            onCreateWaitCompleted = { createWaitCompleted.countDown() },
        )
        val oldCreate = thread(isDaemon = true, name = "test-old-native-create") {
            oldCreateStarted.countDown()
            allowOldCreate.await()
        }
        assertTrue(oldCreateStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(oldCreate)
        controller.attach(
            sourceUrl = "https://example.invalid/replacement.m3u8",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = { errors.incrementAndGet() },
        )
        SwingUtilities.invokeAndWait {}

        SwingUtilities.invokeLater {
            blockEdt.countDown()
            allowEdt.await()
        }
        assertTrue(blockEdt.await(2, TimeUnit.SECONDS))
        assertTrue(createWaitCompleted.await(2, TimeUnit.SECONDS))
        allowOldCreate.countDown()
        oldCreate.join(2_000L)
        assertFalse(oldCreate.isAlive)

        val newCreate = thread(isDaemon = true, name = "test-new-native-create") {
            newCreateStarted.countDown()
            allowNewCreate.await()
        }
        assertTrue(newCreateStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(newCreate)

        allowEdt.countDown()
        SwingUtilities.invokeAndWait {}
        assertEquals(0, errors.get())

        allowNewCreate.countDown()
        controller.releaseBeforeNavigation({}, {})
    }

    @Test
    fun timedOutCreateWaitCannotReportErrorToReplacementSource() {
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val blockEdt = CountDownLatch(1)
        val allowEdt = CountDownLatch(1)
        val createWaitCompleted = CountDownLatch(1)
        val replacementErrors = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {},
            isHostDisplayable = { true },
            resolveHostView = { error("host resolution must remain deferred") },
            createWaitTimeoutMs = 50L,
            onCreateWaitCompleted = { createWaitCompleted.countDown() },
        )
        val create = Thread {
            createStarted.countDown()
            allowCreate.await()
        }.apply { start() }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.attach(
            sourceUrl = "https://example.invalid/waiting.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        SwingUtilities.invokeAndWait {}
        SwingUtilities.invokeLater {
            blockEdt.countDown()
            allowEdt.await()
        }
        assertTrue(blockEdt.await(2, TimeUnit.SECONDS))
        assertTrue(createWaitCompleted.await(2, TimeUnit.SECONDS))

        controller.attach(
            sourceUrl = "https://example.invalid/replacement.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = { replacementErrors.incrementAndGet() },
        )
        allowEdt.countDown()
        SwingUtilities.invokeAndWait {}

        assertEquals(0, replacementErrors.get())
        controller.releaseBeforeNavigation {}
        allowCreate.countDown()
        create.join(2_000)
        assertFalse(create.isAlive)
    }

    @Test
    fun replacementWaitsForSupersededNativeCreateBeforeResolvingHost() {
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val resolvedHosts = AtomicInteger()
        val errors = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {},
            isHostDisplayable = { true },
            resolveHostView = {
                resolvedHosts.incrementAndGet()
                error("resolver should not run while prior create is blocked")
            },
        )
        val create = thread(isDaemon = true, name = "test-superseded-create") {
            createStarted.countDown()
            allowCreate.await()
        }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.attach(
            sourceUrl = "https://example.invalid/replacement.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = { errors.incrementAndGet() },
        )
        SwingUtilities.invokeAndWait {}

        assertEquals(0, resolvedHosts.get())
        assertEquals(0, errors.get())
        val released = CountDownLatch(1)
        controller.releaseBeforeNavigation { released.countDown() }
        allowCreate.countDown()
        assertTrue(released.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun queuedAttachCannotResolveHostAfterReleaseStarts() {
        val edtBlocked = CountDownLatch(1)
        val allowEdt = CountDownLatch(1)
        val resolvedHosts = AtomicInteger()
        val errors = AtomicInteger()
        SwingUtilities.invokeLater {
            edtBlocked.countDown()
            allowEdt.await()
        }
        assertTrue(edtBlocked.await(2, TimeUnit.SECONDS))
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {},
            isHostDisplayable = { true },
            resolveHostView = { resolvedHosts.incrementAndGet().toLong() },
        )
        controller.attach(
            sourceUrl = "https://example.invalid/queued.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = { errors.incrementAndGet() },
        )

        controller.releaseBeforeNavigation {}
        allowEdt.countDown()
        SwingUtilities.invokeAndWait {}

        assertEquals(0, resolvedHosts.get())
        assertEquals(0, errors.get())
    }

    @Test
    fun attachIsRejectedAfterNavigationReleaseStarts() {
        val host = NativePlayerHost()
        val controller = NativePlayerController(host = host, nativeCreate = failNativeCreate, nativeDispose = {})
        val releaseCompleted = CountDownLatch(1)

        controller.releaseBeforeNavigation { releaseCompleted.countDown() }
        assertTrue(releaseCompleted.await(2, TimeUnit.SECONDS))
        controller.attach(
            sourceUrl = "https://example.invalid/late.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )

        assertNull(host.onPeerReady)
        assertNull(controller.pendingSourceForTest())
    }

    @Test
    fun sourceReplacementDisposePreservesControlCallbacks() {
        val host = NativePlayerHost()
        val controller = NativePlayerController(host = host, nativeCreate = failNativeCreate, nativeDispose = {})
        controller.setControlCallbacks(
            onAction = { true },
            onEvent = { _, _ -> true },
            onScrubChange = { true },
            onScrubFinished = { true },
        )
        assertNotNull(host.onCursorActivity)

        controller.dispose()

        assertNotNull(host.onCursorActivity)
    }

    @Test
    fun releaseWaitsForTrackedRejectedHandleDisposal() {
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val released = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDispose.await()
            },
        )

        controller.startTrackedDisposeForTest(42L)
        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))
        controller.releaseBeforeNavigation { released.countDown() }

        assertFalse(released.await(100, TimeUnit.MILLISECONDS))
        allowDispose.countDown()
        assertTrue(released.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun trackedDisposalFailureRejectsRetryBeforeHostResolution() {
        val displayable = AtomicBoolean(false)
        val hostResolutions = AtomicInteger()
        val retryError = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = { error("dispose failed") },
            isHostDisplayable = { displayable.get() },
            resolveHostView = {
                hostResolutions.incrementAndGet()
                error("host resolution must be rejected")
            },
        )
        controller.attach(
            sourceUrl = "https://example.invalid/pending.m3u8",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = { retryError.countDown() },
        )
        controller.startTrackedDisposeForTest(42L)
        controller.disposeInFlightForTest()?.join(2_000L)
        displayable.set(true)

        controller.retry()
        SwingUtilities.invokeAndWait {}

        assertTrue(retryError.await(2, TimeUnit.SECONDS))
        assertEquals(0, hostResolutions.get())
    }

    @Test
    fun failedOrdinaryDisposeRejectsReplacementBeforeHostResolution() {
        val disposeStarted = CountDownLatch(1)
        val allowDisposeFailure = CountDownLatch(1)
        val hostResolutions = AtomicInteger()
        val replacementError = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDisposeFailure.await()
                error("dispose failed")
            },
            isHostDisplayable = { true },
            resolveHostView = {
                hostResolutions.incrementAndGet()
                error("host resolution must be rejected")
            },
        )
        controller.assignNativeHandleForTest(42L)

        controller.dispose()
        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))
        allowDisposeFailure.countDown()
        controller.disposeInFlightForTest()?.join(2_000L)
        controller.attach(
            sourceUrl = "https://example.invalid/replacement.m3u8",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = { replacementError.countDown() },
        )
        SwingUtilities.invokeAndWait {}

        assertTrue(replacementError.await(2, TimeUnit.SECONDS))
        assertEquals(0, hostResolutions.get())
    }

    @Test
    fun failedOrdinaryDisposeBlocksTerminalNavigation() {
        val disposeAttempted = CountDownLatch(1)
        val released = AtomicInteger()
        val failed = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeAttempted.countDown()
                error("dispose failed")
            },
        )
        controller.assignNativeHandleForTest(42L)

        controller.dispose()
        assertTrue(disposeAttempted.await(2, TimeUnit.SECONDS))
        controller.releaseBeforeNavigation(
            onReleased = { released.incrementAndGet() },
            onReleaseFailed = { failed.countDown() },
        )

        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(0, released.get())
    }

    @Test
    fun nativeDisposeFailureCannotBecomeSuccessfulOnRetry() {
        val failures = AtomicInteger()
        val completions = AtomicInteger()
        val firstFailure = CountDownLatch(1)
        val retryFailure = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = { error("dispose failed") },
        )
        controller.assignNativeHandleForTest(42L)

        controller.releaseBeforeNavigation(
            onReleased = { completions.incrementAndGet() },
            onReleaseFailed = {
                if (failures.incrementAndGet() == 1) firstFailure.countDown()
            },
        )
        assertTrue(firstFailure.await(2, TimeUnit.SECONDS))
        controller.releaseBeforeNavigation(
            onReleased = { completions.incrementAndGet() },
            onReleaseFailed = {
                failures.incrementAndGet()
                retryFailure.countDown()
            },
        )

        assertTrue(retryFailure.await(2, TimeUnit.SECONDS))
        assertEquals(0, completions.get())
        assertEquals(2, failures.get())
    }

    @Test
    fun desktopReleaseWaitsForNativeDispose() {
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val released = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDispose.await()
            },
        )
        controller.assignNativeHandleForTest(42L)

        controller.releaseBeforeNavigation { released.countDown() }

        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))
        assertFalse(released.await(100, TimeUnit.MILLISECONDS))
        allowDispose.countDown()
        assertTrue(released.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun blockedNativeDisposeReportsFailureWithoutCompletingNavigation() {
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val disposeFinished = CountDownLatch(1)
        val completed = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDispose.await()
                disposeFinished.countDown()
            },
            releaseTimeoutMs = 50L,
        )
        controller.assignNativeHandleForTest(42L)

        controller.releaseBeforeNavigation(
            onReleased = { completed.incrementAndGet() },
            onReleaseFailed = {
                assertTrue(SwingUtilities.isEventDispatchThread())
                failed.countDown()
            },
        )

        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(0, completed.get())
        allowDispose.countDown()
        assertTrue(disposeFinished.await(2, TimeUnit.SECONDS))
        SwingUtilities.invokeAndWait {}
        assertEquals(0, completed.get())
    }

    @Test
    fun blockedNativeCreateReportsFailureWithoutCompletingNavigation() {
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val completed = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {},
            releaseTimeoutMs = 50L,
        )
        val create = Thread {
            createStarted.countDown()
            allowCreate.await()
        }.apply { start() }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.releaseBeforeNavigation(
            onReleased = { completed.incrementAndGet() },
            onReleaseFailed = {
                assertTrue(SwingUtilities.isEventDispatchThread())
                failed.countDown()
            },
        )

        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(0, completed.get())
        allowCreate.countDown()
        create.join(2_000)
        assertFalse(create.isAlive)
        SwingUtilities.invokeAndWait {}
        assertEquals(0, completed.get())
    }

    @Test
    fun repeatedReleaseCallbacksCompleteOnceOnSwingEdt() {
        val started = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val done = CountDownLatch(2)
        val calls = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                started.countDown()
                unblock.await()
            },
        )
        controller.assignNativeHandleForTest(42L)
        repeat(2) {
            controller.releaseBeforeNavigation {
                assertTrue(SwingUtilities.isEventDispatchThread())
                calls.incrementAndGet()
                done.countDown()
            }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertFalse(done.await(100, TimeUnit.MILLISECONDS))
        unblock.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(2, calls.get())
    }

    @Test
    fun releaseCompletionWaitsForEarlierNativeTeardown() {
        val teardownStarted = CountDownLatch(1)
        val allowTeardown = CountDownLatch(1)
        val releaseCompleted = CountDownLatch(1)
        val controller = NativePlayerController(host = NativePlayerHost(), nativeCreate = failNativeCreate, nativeDispose = {})
        val teardown = thread(isDaemon = true, name = "test-native-teardown") {
            teardownStarted.countDown()
            allowTeardown.await()
        }
        assertTrue(teardownStarted.await(2, TimeUnit.SECONDS))
        controller.setDisposeInFlightForTest(teardown)
        controller.releaseBeforeNavigation { releaseCompleted.countDown() }
        assertFalse(releaseCompleted.await(100, TimeUnit.MILLISECONDS))
        allowTeardown.countDown()
        assertTrue(releaseCompleted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun releaseCompletionWaitsForDisposeStartedWhileCreateIsFinishing() {
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val releaseCompleted = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDispose.await()
            },
        )
        controller.assignNativeHandleForTest(42L)
        val create = thread(isDaemon = true, name = "test-native-create") {
            createStarted.countDown()
            allowCreate.await()
        }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.releaseBeforeNavigation { releaseCompleted.countDown() }
        controller.dispose()
        allowCreate.countDown()
        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))

        assertFalse(releaseCompleted.await(100, TimeUnit.MILLISECONDS))
        allowDispose.countDown()
        assertTrue(releaseCompleted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun releaseCompletionWaitsForInFlightNativeCreate() {
        val host = NativePlayerHost()
        val controller = NativePlayerController(host = host, nativeCreate = failNativeCreate, nativeDispose = {})
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val releaseCompleted = CountDownLatch(1)
        val create = thread(isDaemon = true, name = "test-native-create") {
            createStarted.countDown()
            allowCreate.await()
        }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.releaseBeforeNavigation { releaseCompleted.countDown() }

        assertFalse(releaseCompleted.await(100, TimeUnit.MILLISECONDS))
        allowCreate.countDown()
        assertTrue(releaseCompleted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun releaseCompletionWaitsForDisposalQueuedByFinishingCreate() {
        val edtBlocked = CountDownLatch(1)
        val allowEdt = CountDownLatch(1)
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val releaseCompleted = CountDownLatch(1)
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDispose.await()
            },
        )
        SwingUtilities.invokeLater {
            edtBlocked.countDown()
            allowEdt.await()
        }
        assertTrue(edtBlocked.await(2, TimeUnit.SECONDS))
        val create = thread(isDaemon = true, name = "test-native-create") {
            createStarted.countDown()
            allowCreate.await()
            SwingUtilities.invokeLater {
                controller.startTrackedDisposeForTest(42L)
            }
        }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.releaseBeforeNavigation { releaseCompleted.countDown() }
        allowCreate.countDown()
        create.join(2_000L)
        assertFalse(create.isAlive)
        allowEdt.countDown()
        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))

        assertFalse(releaseCompleted.await(100, TimeUnit.MILLISECONDS))
        allowDispose.countDown()
        assertTrue(releaseCompleted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun timedOutQueuedDisposalNeverCompletesNavigationLater() {
        val edtBlocked = CountDownLatch(1)
        val allowEdt = CountDownLatch(1)
        val createStarted = CountDownLatch(1)
        val allowCreate = CountDownLatch(1)
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val failures = AtomicInteger()
        val completions = AtomicInteger()
        val controller = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = {
                disposeStarted.countDown()
                allowDispose.await()
            },
            releaseTimeoutMs = 50L,
        )
        SwingUtilities.invokeLater {
            edtBlocked.countDown()
            allowEdt.await()
        }
        assertTrue(edtBlocked.await(2, TimeUnit.SECONDS))
        val create = thread(isDaemon = true, name = "test-native-create") {
            createStarted.countDown()
            allowCreate.await()
            SwingUtilities.invokeLater {
                controller.startTrackedDisposeForTest(42L)
            }
        }
        assertTrue(createStarted.await(2, TimeUnit.SECONDS))
        controller.addCreateInFlightForTest(create)

        controller.releaseBeforeNavigation(
            onReleased = { completions.incrementAndGet() },
            onReleaseFailed = {
                assertTrue(SwingUtilities.isEventDispatchThread())
                failures.incrementAndGet()
                failed.countDown()
            },
        )
        allowCreate.countDown()
        create.join(2_000L)
        assertFalse(create.isAlive)
        allowEdt.countDown()
        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(1, failures.get())
        assertEquals(0, completions.get())

        allowDispose.countDown()
        controller.disposeInFlightForTest()?.join(2_000L)
        SwingUtilities.invokeAndWait {}
        assertEquals(1, failures.get())
        assertEquals(0, completions.get())
    }

    @Test
    fun coordinatorSerializesUnboundDisposeBeforeNextControllerCreates() {
        val coordinator = NativePlayerLifecycleCoordinator()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val disposeStarted = CountDownLatch(1)
        val allowDispose = CountDownLatch(1)
        val secondCreated = CountDownLatch(1)
        val first = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = failNativeCreate,
            nativeDispose = { handle ->
                events += "dispose-start-$handle"
                disposeStarted.countDown()
                allowDispose.await()
                events += "dispose-end-$handle"
            },
            lifecycleCoordinator = coordinator,
        )
        first.assignNativeHandleForTest(101L)

        val second = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, source, _, _, _, _, _, _, _, _, _, _ ->
                events += "create-$source"
                secondCreated.countDown()
                202L
            },
            nativeDispose = { handle -> events += "dispose-second-$handle" },
            isHostDisplayable = { true },
            resolveHostView = { 1L },
            lifecycleCoordinator = coordinator,
        )

        first.dispose()
        assertTrue(disposeStarted.await(2, TimeUnit.SECONDS))

        second.attach(
            sourceUrl = "https://example.invalid/next.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        SwingUtilities.invokeAndWait {}
        assertFalse(secondCreated.await(100, TimeUnit.MILLISECONDS))

        allowDispose.countDown()
        assertTrue(secondCreated.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                "dispose-start-101",
                "dispose-end-101",
                "create-https://example.invalid/next.mp4",
            ),
            events.toList(),
        )

        val releasedSecond = CountDownLatch(1)
        second.releaseBeforeNavigation { releasedSecond.countDown() }
        assertTrue(releasedSecond.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun coordinatorSerializesSupersededCreateDisposalBeforeNextControllerCreates() {
        val coordinator = NativePlayerLifecycleCoordinator()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val firstCreateStarted = CountDownLatch(1)
        val allowFirstCreate = CountDownLatch(1)
        val secondCreated = CountDownLatch(1)

        val first = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, _, _, _, _, _, _, _, _, _, _, _ ->
                events += "create-1-start"
                firstCreateStarted.countDown()
                allowFirstCreate.await()
                events += "create-1-end"
                111L
            },
            nativeDispose = { handle -> events += "dispose-1-$handle" },
            isHostDisplayable = { true },
            resolveHostView = { 1L },
            lifecycleCoordinator = coordinator,
        )
        val second = NativePlayerController(
            host = NativePlayerHost(),
            nativeCreate = { _, _, _, _, _, _, _, _, _, _, _, _ ->
                events += "create-2"
                secondCreated.countDown()
                222L
            },
            nativeDispose = { handle -> events += "dispose-2-$handle" },
            isHostDisplayable = { true },
            resolveHostView = { 1L },
            lifecycleCoordinator = coordinator,
        )

        first.attach(
            sourceUrl = "https://example.invalid/first.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        assertTrue(firstCreateStarted.await(2, TimeUnit.SECONDS))

        // Unbound unmount calls dispose() while first's create is still in flight.
        first.dispose()

        second.attach(
            sourceUrl = "https://example.invalid/second.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        SwingUtilities.invokeAndWait {}
        assertFalse(secondCreated.await(100, TimeUnit.MILLISECONDS))

        allowFirstCreate.countDown()
        assertTrue(secondCreated.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf("create-1-start", "create-1-end", "dispose-1-111", "create-2"),
            events.toList(),
        )

        val releasedSecond = CountDownLatch(1)
        second.releaseBeforeNavigation { releasedSecond.countDown() }
        assertTrue(releasedSecond.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun coordinatorRemovesCompletedWorkersImmediatelyAndDoesNotRetainClosedControllers() {
        val coordinator = NativePlayerLifecycleCoordinator()
        val disposedLatch = CountDownLatch(1)

        fun createAndCloseViaRelease(): Pair<WeakReference<NativePlayerController>, WeakReference<NativePlayerHost>> {
            val host = NativePlayerHost()
            val controller = NativePlayerController(
                host = host,
                nativeCreate = failNativeCreate,
                nativeDispose = { disposedLatch.countDown() },
                lifecycleCoordinator = coordinator,
            )
            controller.assignNativeHandleForTest(301L)
            val released = CountDownLatch(1)
            controller.releaseBeforeNavigation { released.countDown() }
            assertTrue(released.await(2, TimeUnit.SECONDS))
            return WeakReference(controller) to WeakReference(host)
        }

        fun createAndCloseViaDispose(): WeakReference<NativePlayerController> {
            val done = CountDownLatch(1)
            val controller = NativePlayerController(
                host = NativePlayerHost(),
                nativeCreate = failNativeCreate,
                nativeDispose = { done.countDown() },
                lifecycleCoordinator = coordinator,
            )
            controller.assignNativeHandleForTest(302L)
            controller.dispose()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (coordinator.trackedWorkerCountForTest != 0 && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            return WeakReference(controller)
        }

        val (releasedControllerRef, releasedHostRef) = createAndCloseViaRelease()
        assertTrue(disposedLatch.await(2, TimeUnit.SECONDS))
        val releaseDrainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (coordinator.trackedWorkerCountForTest != 0 && System.nanoTime() < releaseDrainDeadline) {
            Thread.sleep(10)
        }
        assertEquals(0, coordinator.trackedWorkerCountForTest, "completed release worker must remove itself without a subsequent playback")

        val disposedControllerRef = createAndCloseViaDispose()
        assertEquals(0, coordinator.trackedWorkerCountForTest, "completed dispose worker must remove itself without a subsequent playback")

        repeat(8) {
            System.gc()
            if (releasedControllerRef.get() == null && releasedHostRef.get() == null && disposedControllerRef.get() == null) {
                return@repeat
            }
            Thread.sleep(25)
        }
        assertNull(releasedControllerRef.get(), "coordinator must not retain closed controller after releaseBeforeNavigation")
        assertNull(releasedHostRef.get(), "coordinator must not retain closed host after releaseBeforeNavigation")
        assertNull(disposedControllerRef.get(), "coordinator must not retain closed controller after dispose")
    }

    @Test
    fun reparentedPipHostIsPreservedAcrossSourceReplacementAndMidCreateTransitions() {
        val mainHost = NativePlayerHost()
        val pipHost = NativePlayerHost()
        val createdHostPointers = Collections.synchronizedList(mutableListOf<Long>())
        val reparentedHandles = Collections.synchronizedList(mutableListOf<Pair<Long, Long>>())
        val nextHandle = AtomicInteger(10)
        val allowThirdCreate = CountDownLatch(1)
        val thirdCreateStarted = CountDownLatch(1)

        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override fun create(
                hostViewPtr: Long,
                sourceUrl: String,
                headerLines: Array<String>,
                lavfOptions: String,
                playWhenReady: Boolean,
                initialPositionMs: Long,
                initialProgressFraction: Float,
                controlsPageUrl: String,
                decoderPriority: Int,
                nvidiaRtxSuperResolutionEnabled: Boolean,
                nvidiaRtxHdrEnabled: Boolean,
                eventSink: NativePlayerEventSink,
                inMiniPlayer: Boolean,
                remoteCommandsEnabled: Boolean,
            ): Long {
                createdHostPointers += hostViewPtr
                if (sourceUrl.endsWith("ep3.mp4")) {
                    thirdCreateStarted.countDown()
                    allowThirdCreate.await(3, TimeUnit.SECONDS)
                }
                return nextHandle.incrementAndGet().toLong()
            }

            override fun reparentSurface(handle: Long, hostViewPtr: Long): Boolean {
                reparentedHandles += handle to hostViewPtr
                return true
            }
        }

        val controller = NativePlayerController(
            host = mainHost,
            backend = backend,
            isHostDisplayable = { true },
            resolveHostView = { 100L },
            isComponentDisplayable = { true },
            resolveComponentView = { component -> if (component === pipHost) 200L else 100L },
        )

        // 1. Initial episode attaches in the main host (100L).
        controller.attach(
            sourceUrl = "https://example.invalid/ep1.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        val ep1Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (createdHostPointers.size < 1 && System.nanoTime() < ep1Deadline) {
            Thread.sleep(10)
        }
        SwingUtilities.invokeAndWait {}
        assertEquals(listOf(100L), createdHostPointers.toList())

        // 2. Enter PiP: reparents handle 11L to pipHost (200L).
        SwingUtilities.invokeAndWait {
            assertTrue(controller.reparentSurface(pipHost))
            controller.setPictureInPictureActive(true)
        }
        assertEquals(listOf(11L to 200L), reparentedHandles.toList())

        // 3. Episode/source replacement (dispose + attach, matching NativePlayerSurface) creates handle 12L in pipHost (200L).
        controller.dispose()
        controller.attach(
            sourceUrl = "https://example.invalid/ep2.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        val ep2Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (createdHostPointers.size < 2 && System.nanoTime() < ep2Deadline) {
            Thread.sleep(10)
        }
        SwingUtilities.invokeAndWait {}
        assertEquals(
            listOf(100L, 200L),
            createdHostPointers.toList(),
            "replacement handle created during PiP must target the floating PiP host rather than the 1dp main-window anchor",
        )

        // 4. Exit PiP mid-create of ep3: handle 13L starts creating in pipHost (200L) and reparents back to mainHost (100L) on completion.
        controller.dispose()
        controller.attach(
            sourceUrl = "https://example.invalid/ep3.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        assertTrue(thirdCreateStarted.await(3, TimeUnit.SECONDS))
        SwingUtilities.invokeAndWait {
            assertTrue(controller.reparentSurface(mainHost))
            controller.setPictureInPictureActive(false)
        }
        allowThirdCreate.countDown()
        val ep3Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (reparentedHandles.size < 2 && System.nanoTime() < ep3Deadline) {
            Thread.sleep(10)
        }
        SwingUtilities.invokeAndWait {}
        assertEquals(listOf(11L to 200L, 13L to 100L), reparentedHandles.toList())

        // 5. Subsequent source attaches back in mainHost (100L).
        controller.dispose()
        controller.attach(
            sourceUrl = "https://example.invalid/ep4.mp4",
            sourceHeaders = emptyMap(),
            playWhenReady = true,
            initialPositionMs = 0L,
            decoderPriority = 0,
            nvidiaRtxSuperResolutionEnabled = false,
            onError = {},
        )
        val ep4Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (createdHostPointers.size < 4 && System.nanoTime() < ep4Deadline) {
            Thread.sleep(10)
        }
        SwingUtilities.invokeAndWait {}
        assertEquals(listOf(100L, 200L, 200L, 100L), createdHostPointers.toList())
        controller.releaseBeforeNavigation {}
    }
}

private fun NativePlayerController.pendingSourceForTest(): Any? =
    javaClass.getDeclaredField("pendingSource").let { field ->
        field.isAccessible = true
        field.get(this)
    }

private fun NativePlayerController.startTrackedDisposeForTest(value: Long) {
    javaClass.getDeclaredMethod("startTrackedDisposeLocked", Long::class.javaPrimitiveType).also { method ->
        method.isAccessible = true
        method.invoke(this, value)
    }
}

private fun NativePlayerController.disposeInFlightForTest(): Thread? =
    javaClass.getDeclaredField("disposeInFlight").let { field ->
        field.isAccessible = true
        field.get(this) as? Thread
    }

private fun NativePlayerController.setDisposeInFlightForTest(value: Thread) {
    javaClass.getDeclaredField("disposeInFlight").also { field ->
        field.isAccessible = true
        field.set(this, value)
    }
}

@Suppress("UNCHECKED_CAST")
private fun NativePlayerController.addCreateInFlightForTest(value: Thread) {
    javaClass.getDeclaredField("createsInFlight").also { field ->
        field.isAccessible = true
        (field.get(this) as MutableSet<Thread>) += value
    }
}
