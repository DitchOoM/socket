package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A server's trace factory is application code: it runs off the server's loop, so one that blocks or throws for one
 * accepted connection delays no connection, its own included, and a recorder that arrives late still receives its
 * connection's whole trace.
 */
class CoreServerTraceFactoryOffLoopTests {
    @Test
    fun aBlockingTraceFactoryForOneAcceptedConnectionDelaysNoConnection() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreServerTraceFactoryOffLoopTests::class) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val asked = AtomicInteger()
                val late = CopyOnWriteArrayList<TraceEvent>()
                val trace =
                    QuicTraceCapture.perConnection({
                        when (asked.getAndIncrement()) {
                            0 -> {
                                entered.countDown()
                                release.await()
                                TraceSink { late += it }
                            }
                            else -> TraceSink { }
                        }
                    })
                withCoreEchoServer(realClock, options = coreTestOptions.withTrace(Tracing.Captured(trace)).forServer()) { server ->
                    val first =
                        async(
                            Dispatchers.IO,
                        ) { runCatching { connectCore(realClock, server.port, timeout = 3.seconds, loops = realClock.loops) } }
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocking factory was asked")
                        val other = runCatching { connectCore(realClock, server.port, timeout = 3.seconds, loops = realClock.loops) }
                        assertTrue(other.isSuccess, "a connection waited on another's blocked factory: ${other.exceptionOrNull()}")
                        other.getOrThrow().connection.close(QuicError.NoError)
                        val own = first.await()
                        assertTrue(own.isSuccess, "a connection waited on its own blocked factory: ${own.exceptionOrNull()}")
                    } finally {
                        release.countDown()
                        first.await().onSuccess { it.connection.close(QuicError.NoError) }
                    }
                    // The recorder arrived after its connection's first datagrams: it still receives them, and no gap.
                    withTimeoutOrNull(5.seconds) { while (late.none { it is TraceEvent.DgramIn }) delay(10.milliseconds) }
                    assertTrue(late.any { it is TraceEvent.DgramIn }, "the late recorder received no datagram: $late")
                    assertTrue(late.none { it is TraceEvent.Drop }, "the late recorder was told of a gap: $late")
                }
            }
        }

    @Test
    fun aThrowingTraceFactoryLeavesItsConnectionServed() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreServerTraceFactoryOffLoopTests::class) {
                val trace = Tracing.Captured(QuicTraceCapture.perConnection({ throw IllegalStateException("no sink today") }))
                withCoreEchoServer(realClock, options = coreTestOptions.withTrace(trace).forServer()) { server ->
                    repeat(2) {
                        val client = runCatching { connectCore(realClock, server.port, timeout = 3.seconds, loops = realClock.loops) }
                        assertTrue(client.isSuccess, "a throwing factory refused its connection: ${client.exceptionOrNull()}")
                        client.getOrThrow().connection.close(QuicError.NoError)
                    }
                }
            }
        }
}
