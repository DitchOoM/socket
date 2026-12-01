package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicCloseException
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A connect's deadline and its caller's cancellation bound its wait for the setup lane even while the lane's one worker
 * is blocked, not suspended: the connect ends at its deadline as [QuicConnectionEnd.HandshakeTimedOut], a cancelled
 * caller returns at once, and a setup that finishes after its caller left is released whole by the lane.
 */
class CoreBusyLaneTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aConnectWaitingOnABlockedLaneEndsAtItsTimeout() =
        recordedBlocking {
            withLaneHeld {
                val started = TimeSource.Monotonic.markNow()
                val connect = withTimeout(HANG_GUARD) { connectQuicOnCore(peer(UNUSED_PORT), coreTestOptions, TransportConfig(), TIMEOUT) }
                val took = started.elapsedNow()
                assertIs<QuicConnectionEnd.HandshakeTimedOut>(assertIs<QuicConnect.Failed>(connect).end)
                assertTrue(took < TIMEOUT + SLACK, "the connect ended within its $TIMEOUT while the lane was blocked: it took $took")
            }
        }

    @Test
    fun aCoreConnectWaitingOnABlockedLaneEndsAtItsDeadline() =
        recordedBlocking {
            withLaneHeld {
                val started = TimeSource.Monotonic.markNow()
                val ended =
                    assertFailsWith<QuicCloseException> {
                        withTimeout(HANG_GUARD) { connect(UNUSED_PORT, BufferFactory.network()) }
                    }
                val took = started.elapsedNow()
                assertIs<QuicConnectionEnd.HandshakeTimedOut>(ended.end)
                assertTrue(took < TIMEOUT + SLACK, "the core connect ended within its $TIMEOUT while the lane was blocked: it took $took")
            }
        }

    @Test
    fun aCallerCancelledWhileTheLaneIsBlockedReturnsAtOnce() =
        recordedBlocking {
            withLaneHeld {
                // Undispatched: by the time launch returns, the connect waits for the lane.
                val connect =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        connectQuicOnCore(peer(UNUSED_PORT), coreTestOptions, TransportConfig(), LANE_HOLD * 2)
                    }
                val started = TimeSource.Monotonic.markNow()
                withTimeout(HANG_GUARD) { connect.cancelAndJoin() }
                val took = started.elapsedNow()
                assertTrue(took < SLACK, "the cancelled connect returned while the lane was still blocked: it took $took")
            }
        }

    @Test
    fun aSetupStillRunningWhenItsCallerLeftIsReleasedWholeByTheLane() =
        recordedBlocking {
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
                val factory = FreeCountingFactory(BufferFactory.network())
                // The connect's own route probe blocks the lane past its deadline.
                val probe = CountDownLatch(1)
                val started = TimeSource.Monotonic.markNow()
                val ended =
                    assertFailsWith<QuicCloseException> {
                        withTimeout(HANG_GUARD) {
                            connect(silent.localPort, factory) { route ->
                                probe.await(LANE_HOLD.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                                route.routeSourceAddress()
                            }
                        }
                    }
                val took = started.elapsedNow()
                probe.countDown()
                assertIs<QuicConnectionEnd.HandshakeTimedOut>(ended.end)
                assertTrue(took < TIMEOUT + SLACK, "the connect ended within its $TIMEOUT while its own setup blocked: it took $took")
                val unfreed = withTimeout(HANG_GUARD) { factory.unfreedOnceTheLaneEnded() }
                assertEquals(emptyList(), unfreed.map { it.toString() }, "edge buffers of the abandoned setup never freed")
                assertEquals(emptyList(), factory.notFreedOnce().map { it.toString() }, "edge buffers not freed exactly once")
            }
        }

    @Test
    fun theLeakCheckOfASetupWhoseCallerLeftWaitsForTheLaneToEndIt() =
        recordedBlocking {
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
                val factory = FreeCountingFactory(BufferFactory.network())
                val onLane = CompletableDeferred<Unit>()
                // Blocks the lane, not suspends: the cancelled setup cannot end until it is let go, and then allocates.
                val held = CountDownLatch(1)
                try {
                    val caller =
                        launch(Dispatchers.IO) {
                            connect(silent.localPort, factory) {
                                onLane.complete(Unit)
                                held.await()
                                RouteSource.Resolved(LOOPBACK)
                            }
                        }
                    withTimeout(HANG_GUARD) { onLane.await() }
                    caller.cancelAndJoin()
                    // The caller left; its setup is held on the lane and has allocated nothing yet.
                    val check = async(start = CoroutineStart.UNDISPATCHED) { factory.unfreedOnceTheLaneEnded() }
                    if (check.isCompleted) {
                        fail(
                            "step CallerLeftSetupHeld: the leak check returned while the abandoned setup still ran on " +
                                "the lane, with ${check.await().size} unfreed; the setup's edge buffers so far: " +
                                factory.edgeBuffers().ifEmpty { "none" },
                        )
                    }
                    held.countDown()
                    val unfreed = withTimeout(HANG_GUARD) { check.await() }
                    val buffers = factory.edgeBuffers()
                    assertTrue(buffers.isNotEmpty(), "step LaneLetGo: the setup let go on the lane allocated its edge buffers")
                    assertEquals(emptyList(), unfreed.map { it.toString() }, "step LaneEnded: edge buffers the lane never freed")
                    assertEquals(
                        emptyList(),
                        factory.notFreedOnce().map { it.toString() },
                        "step LaneEnded: edge buffers not freed exactly once",
                    )
                } finally {
                    held.countDown()
                }
            }
        }

    private suspend fun connect(
        port: Int,
        factory: BufferFactory,
        routeSource: suspend (UdpSocketChannelFactory) -> RouteSource = { it.routeSourceAddress() },
    ): CoreClient =
        withContext(Dispatchers.IO) {
            coreConnect(
                mismatch = MismatchResponse.Fail,
                host = LOOPBACK,
                port = port,
                serverName = "localhost",
                options = coreTestOptions,
                factory = factory,
                api = platformQuicheApi(),
                deadline = ConnectDeadline.after(TIMEOUT),
                readPolicy = ReadPolicy.Bounded(TIMEOUT),
                writePolicy = WritePolicy.Bounded(TIMEOUT),
                loops = loops,
                flight = TEST_FLIGHT,
                routeSource = routeSource,
            )
        }

    private fun peer(port: Int) = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"

        /** Nothing listens here; a connect that got past the lane would wait out its handshake. */
        const val UNUSED_PORT = 9
        val TIMEOUT = 2.seconds
        val HANG_GUARD = 20.seconds

        /** Scheduling slack past the timeout for the answer to come back. */
        val SLACK = 2.seconds
    }
}
