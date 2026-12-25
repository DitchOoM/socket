package com.ditchoom.http.h3.client

import com.ditchoom.http.Scheme
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * An app that cancels its scope and then shuts the client down: the lane's close must still run and its end must be heard, or the
 * shutdown waits for ever. The lane's own scope is cancelled first in each row.
 */
class Http3LaneCancelledScopeTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private suspend fun cancelledThen(end: (lane: Http3Lane, control: PushedStream) -> Unit) =
        coroutineScope {
            val control = PushedStream()
            control.push(listOf(Http3StreamType.CONTROL.toInt()) + H3Wire.frame(Http3Frame.Settings(emptyList())))
            val connection =
                FakeQuicConnection(
                    ArrayDeque(uniSinks(*clientUniIds)),
                    incoming = listOf(peerStream(3, control)),
                    bidi = ArrayDeque(listOf(FakeStream(0, PushedStream()))),
                )
            val http3 = bootstrapClient(this, connection, TransportConfig.Default.leaked())
            val calls = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
            val lane = Http3Lane(http3, calls, Scheme.Https).watching()
            try {
                calls.cancel()
                end(lane, control)
                withContext(Dispatchers.Default) { withTimeout(10.seconds) { lane.awaitEnd() } }
            } finally {
                control.finish()
            }
        }

    @Test
    fun anAbortAfterTheScopeWasCancelledStillEndsTheConnection() =
        recordedTest {
            cancelledThen { lane, _ -> lane.abort() }
        }

    /** Nobody closes the lane: its connection ends by itself. */
    @Test
    fun aConnectionThatEndsAfterTheScopeWasCancelledIsHeardByWhoWaits() =
        recordedTest {
            cancelledThen { _, control -> control.finish() }
        }

    @Test
    fun aDrainAfterTheScopeWasCancelledStillEndsTheConnection() =
        recordedTest {
            cancelledThen { lane, _ ->
                // drain suspends until the end; start it on its own and let the test await the end itself
                CoroutineScope(Job()).launch { lane.drain() }
            }
        }
}
