package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connection's close returns once its connection was released, however the connection stopped existing: its loop's
 * pass threw, its loop set closed, its server closed or its server's loop failed, its caller left the close, or two
 * callers closed it at once. Each wait is bounded, so a release that never comes fails by name.
 */
class CoreCloseReleaseTests {
    @Test
    fun aCloseReturnsAfterItsLoopsPassThrewAndItsSocketsCloseThrew() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreCloseReleaseTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        val client =
                            withContext(Dispatchers.IO) { connectCore(realClock, server.port, loops = loops, wrapIo = ::CloseThrows) }
                        val public = client.connection.public()
                        client.loop.port.submit(ThrowingWork(IllegalStateException("planted in a pass")))
                        ended(client.connection)
                        closeReturns("its loop's pass threw and its socket's close threw") { public.close() }
                    } finally {
                        loops.close()
                    }
                }
            }
        }

    @Test
    fun aCloseReturnsAfterItsLoopSetClosedWithItOpenAndItsSocketsCloseThrew() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreCloseReleaseTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    val client = withContext(Dispatchers.IO) { connectCore(realClock, server.port, loops = loops, wrapIo = ::CloseThrows) }
                    val public = client.connection.public()
                    loops.close()
                    ended(client.connection)
                    closeReturns("its loop set closed with it open and its socket's close threw") { public.close() }
                }
            }
        }

    @Test
    fun anAcceptedConnectionsCloseReturnsAfterItsServerClosedWithItOpen() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreCloseReleaseTests::class) {
                val accepted = CompletableDeferred<CoreConnection>()
                withCoreEchoServer(realClock, onAccepted = { accepted.complete(it) }) { server ->
                    val client = withContext(Dispatchers.IO) { connectCore(realClock, server.port, loops = realClock.loops) }
                    try {
                        val served = withTimeout(BOUND) { accepted.await() }.public()
                        server.close()
                        closeReturns("its server closed with it open") { served.close() }
                    } finally {
                        closeReturns("the client's server closed") { client.connection.public().close() }
                    }
                }
            }
        }

    @Test
    fun anAcceptedConnectionsCloseReturnsAfterItsServersLoopFailed() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreCloseReleaseTests::class) {
                val accepted = CompletableDeferred<CoreConnection>()
                withCoreEchoServer(realClock, onAccepted = { accepted.complete(it) }) { server ->
                    val client = withContext(Dispatchers.IO) { connectCore(realClock, server.port, loops = realClock.loops) }
                    try {
                        val connection = withTimeout(BOUND) { accepted.await() }
                        val served = connection.public()
                        server.loop.port.submit(ThrowingWork(IllegalStateException("planted in the server's pass")))
                        ended(connection)
                        closeReturns("its server's loop failed") { served.close() }
                    } finally {
                        closeReturns("the client's server failed") { client.connection.public().close() }
                    }
                }
            }
        }

    @Test
    fun aCallerThatLeavesACloseWaitingOnTheReleaseReturnsAndTheNextCloseReturnsOnceReleased() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreCloseReleaseTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val held = HeldFree()
                    val client =
                        withContext(
                            Dispatchers.IO,
                        ) { connectCore(realClock, server.port, api = held.wrap(platformQuicheApi()), loops = realClock.loops) }
                    val public = client.connection.public()
                    try {
                        val left = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { public.close() }
                        held.awaitEntered()
                        left.cancel()
                        val returned = withTimeoutOrNull(BOUND) { left.join() }
                        assertTrue(
                            returned != null && left.isCancelled,
                            "a close its caller left did not return while quiche's free was held",
                        )
                    } finally {
                        held.letClose()
                    }
                    closeReturns("its first caller left it while quiche's free was held") { public.close() }
                }
            }
        }

    @Test
    fun twoCallersClosingAtOnceBothReturnOnceReleased() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreCloseReleaseTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val held = HeldFree()
                    val client =
                        withContext(
                            Dispatchers.IO,
                        ) { connectCore(realClock, server.port, api = held.wrap(platformQuicheApi()), loops = realClock.loops) }
                    val public = client.connection.public()
                    try {
                        val first = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { public.close() }
                        val second = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { public.close() }
                        held.awaitEntered()
                        held.letClose()
                        closeReturns("two callers closed it at once (the first)") { first.await() }
                        closeReturns("two callers closed it at once (the second)") { second.await() }
                    } finally {
                        held.letClose()
                    }
                }
            }
        }

    private suspend fun ended(connection: CoreConnection) = withTimeout(BOUND) { connection.edge.closed.await() }

    private suspend fun closeReturns(
        situation: String,
        close: suspend () -> ShutdownReport,
    ): ShutdownReport =
        withTimeoutOrNull(BOUND) { close() } ?: throw AssertionError("close() did not return after $situation: released never completed")

    /** A socket whose close closes it and then throws, as a JDK channel's may. */
    private class CloseThrows(
        private val inner: DatagramBatchIo,
    ) : DatagramBatchIo by inner {
        override fun close(): SocketClosed {
            inner.close()
            throw IllegalStateException("planted in a socket's close")
        }
    }

    /** Holds quiche's free of the connection, on the thread inside, until [letClose]: the close cannot return before then. */
    private class HeldFree {
        private val entered = CountDownLatch(1)
        private val open = CountDownLatch(1)

        fun wrap(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connFree(conn: QuicheConn) {
                    entered.countDown()
                    holdingALoopOnPurpose("quiche's free is held on the loop, so a close cannot return before the test lets it") {
                        open.await(HOLD_SECONDS, TimeUnit.SECONDS)
                    }
                    inner.connFree(conn)
                }
            }

        suspend fun awaitEntered() {
            val reached = withContext(Dispatchers.IO) { entered.await(HOLD_SECONDS, TimeUnit.SECONDS) }
            assertTrue(reached, "quiche's free was never reached")
        }

        fun letClose() = open.countDown()
    }

    /** Loop work that throws [planted] when the loop runs it. */
    private class ThrowingWork(
        private val planted: Exception,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) = throw planted

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        val BOUND = 10.seconds
        const val HOLD_SECONDS = 10L
    }
}
