package com.ditchoom.http.h3

import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A connection whose scope was over before its router's first turn: nobody will read the peer's SETTINGS, and who waits for them is told. */
class RouterNeverRanTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun whoWaitsForThePeersSettingsIsTold() =
        recordedTest {
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val connection = FakeQuicConnection(ArrayDeque(uniSinks(*clientUniIds)), incoming = emptyList())
            val client: Http3Connection = bootstrapClient(scope, connection)
            // The router is started and has not run.
            scope.cancel()
            val waiting = async { runCatching { client.peerSettings() } }
            runCurrent()
            val told = waiting.isCompleted
            if (!told) waiting.cancel()
            assertTrue(told, "the wait for SETTINGS goes on")
            val why = assertIs<Http3StreamException>(waiting.await().exceptionOrNull())
            assertEquals<Http3Violation>(Http3Violation.ConnectionClosedBeforeSettings, why.violation)
        }
}
