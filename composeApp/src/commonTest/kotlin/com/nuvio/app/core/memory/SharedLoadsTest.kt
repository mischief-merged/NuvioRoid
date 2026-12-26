package com.nuvio.app.core.memory

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class SharedLoadsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = TestTimeSource()
    private val loads = SharedLoads<String, String>(scope, retryFailedAfter = 1.minutes, timeSource = clock)

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun callersWaitingForTheSameKeyShareOneLoad() = runBlocking {
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async { loads.load("a") { calls++; started.complete(Unit); release.await(); "value" } }
        withTimeout(5_000) { started.await() }
        val second = async { loads.load("a") { calls++; "other" } }
        val otherKey = async { loads.load("b") { "b-value" } }
        assertEquals("b-value", withTimeout(5_000) { otherKey.await() })
        release.complete(Unit)
        assertEquals("value", withTimeout(5_000) { first.await() })
        assertEquals("value", withTimeout(5_000) { second.await() })
        assertEquals(1, calls)
    }

    @Test
    fun aFinishedLoadIsNotKept() = runBlocking {
        var calls = 0
        assertEquals("1", loads.load("a") { (++calls).toString() })
        assertEquals("2", loads.load("a") { (++calls).toString() })
    }

    @Test
    fun anEmptyLoadIsRememberedOnlyForAWhile() = runBlocking {
        assertFalse(loads.failedRecently("a"))
        assertNull(loads.load("a") { null })
        assertTrue(loads.failedRecently("a"))
        assertFalse(loads.failedRecently("b"))
        clock += 2.minutes
        assertFalse(loads.failedRecently("a"))
    }

    @Test
    fun aLoadThatWorksClearsAnEarlierFailure() = runBlocking {
        assertNull(loads.load("a") { null })
        assertEquals("value", loads.load("a") { "value" })
        assertFalse(loads.failedRecently("a"))
    }

    @Test
    fun aLoadThatThrowsFailsEveryWaiterAndIsRemembered() = runBlocking {
        assertFailsWith<IllegalStateException> { loads.load("a") { error("refused") } }
        assertTrue(loads.failedRecently("a"))
        assertEquals("value", loads.load("a") { "value" })
    }

    @Test
    fun aCallerThatStopsWaitingDoesNotCancelTheLoadForTheOthers() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val impatient = async(Dispatchers.Default) { loads.load("a") { started.complete(Unit); release.await(); "value" } }
        withTimeout(5_000) { started.await() }
        val patient = async { loads.load("a") { "other" } }
        impatient.cancelAndJoin()
        release.complete(Unit)
        assertEquals("value", withTimeout(5_000) { patient.await() })
        assertFalse(loads.failedRecently("a"))
    }
}
