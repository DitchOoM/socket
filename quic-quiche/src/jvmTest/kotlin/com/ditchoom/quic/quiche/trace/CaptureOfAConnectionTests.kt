package com.ditchoom.quic.quiche.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.edge.CoreClient
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A capture's memory over the life of real connections: whatever way each ends, the capture holds nothing after the last. */
class CaptureOfAConnectionTests {
    private fun recording(capture: QuicTraceCapture) = coreTestOptions.withTrace(Tracing.Captured(capture))

    /** What the public close does: it asks, and waits until quiche let go of the connection and its records were handed on. */
    private suspend fun closeWhole(client: CoreClient) {
        client.connection.close(QuicError.NoError)
        client.connection.edge.freed
            .await()
    }

    /** The sink is stopped at the connection's last event: only the trace is waited for. */
    @Test
    fun aCloseReturnsOnlyOnceTheSinkHasTheEnd() =
        recordedBlocking {
            val atTheEnd = CompletableDeferred<Unit>()
            val goOn = CountDownLatch(1)
            val writes = memoryOfItsOwn()
            val capture =
                QuicTraceCapture
                    .sharing { event ->
                        if (event is TraceEvent.State && "Closed" in event.name) {
                            atTheEnd.complete(Unit)
                            goOn.await()
                        }
                    }.withWrites(writes)
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, options = recording(capture), loops = realClock.loops)
                val closing = async { closeWhole(client) }
                try {
                    withTimeout(HANG_GUARD) { atTheEnd.await() }
                    assertNull(withTimeoutOrNull(200.milliseconds) { closing.await() }, "the close returned before the sink had its end")
                } finally {
                    goOn.countDown()
                }
                withTimeout(HANG_GUARD) { closing.await() }
            }
        }

    @Test
    fun aConnectNobodyAnswersLeavesNoMemoryInItsCapture() =
        recordedBlocking {
            val writes = memoryOfItsOwn()
            val capture = QuicTraceCapture.sharing(TraceSink { }).withWrites(writes)
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
                assertFailsWith<QuicCloseException> {
                    connectCore(
                        realClock,
                        silent.localPort,
                        options = recording(capture),
                        timeout = 100.milliseconds,
                        loops = realClock.loops,
                    )
                }
            }
            withTimeout(HANG_GUARD) { Quiche.awaitMemoryBack(writes) }
        }

    /** A stuck sink may keep a recording after its connection closed: nothing of it is in memory that the connection's owner takes back. */
    @Test
    fun aConnectionsOwnFactoryGivesNothingToItsRecording() =
        recordedBlocking {
            val sizes = ConcurrentLinkedQueue<Int>()
            val factory =
                object : BufferFactory by BufferPool.io {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer = BufferPool.io.allocate(size, byteOrder).also { sizes += size.toIntOrThrow() }
                }
            val writes = memoryOfItsOwn(memory = MEMORY.bytes)
            withCoreEchoServer(realClock) { server ->
                val options = recording(QuicTraceCapture.sharing { }.withWrites(writes))
                closeWhole(connectCore(realClock, server.port, options = options, factory = factory, loops = realClock.loops))
            }
            assertTrue(sizes.isNotEmpty(), "the connection takes its own memory from it")
            assertTrue(MEMORY !in sizes, "asked the connection's factory for the recording's memory: $sizes")
        }

    private companion object {
        val HANG_GUARD = 60.seconds

        /** A size nothing but the recording asks for. */
        const val MEMORY = 3 * 1024 * 1024 + 7
    }
}
