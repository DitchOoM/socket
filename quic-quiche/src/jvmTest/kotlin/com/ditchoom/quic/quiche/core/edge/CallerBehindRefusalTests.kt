package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/** A caller never sends a connection's datagrams ahead of ones the loop wrote for it and the socket refused. */
class CallerBehindRefusalTests {
    /** Loops whose sockets lend callers lanes, whatever this host's own rule. */
    private val loops = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /**
     * The socket refuses the loop's batch as full; the loop sends it again once the socket is writable. Until then the
     * connection is the loop's: a caller arriving between the refusal and the retry leaves its work for the loop rather
     * than sending a later packet number first.
     *
     * The two writes are on two streams: the first may still be in its call when the loop already sends its bytes, and a stream has one sender.
     */
    @Test
    fun aCallerNeverSendsAheadOfDatagramsTheSocketRefusedTheLoop() =
        recordedBlocking {
            skipOnMissingNativeLib(CallerBehindRefusalTests::class) {
                withEchoServer(realClock) { port ->
                    val held = arrayOfNulls<RefusingLoopSend>(1)
                    val client = connectCore(realClock, port, loops = loops) { RefusingLoopSend(it).also { io -> held[0] = io } }
                    val io = held[0]!!
                    val counts = client.conn.counts
                    val payload = Random(7).nextBytes(ECHO_BYTES)
                    withContext(Dispatchers.Default) {
                        val stream = client.connection.openStream()
                        val another = client.connection.openStream()
                        assertContentEquals(payload, echoOver(stream, payload), "the first echo")
                        io.refuseNextLoopSend()
                        // A main-thread caller hands its write to the loop; the socket refuses the loop's send of it.
                        val handed = async { withContext(MainCaller) { stream.writeFully(bytes(payload), 10.seconds) } }
                        assertTrue(io.retrying.await(10, TimeUnit.SECONDS), "the loop sends the refused datagrams again, held")
                        val placedBefore = counts.enteredInPlace + counts.leftForHolder + counts.handedToLoop
                        val written = async { another.writeFully(bytes(payload), 10.seconds) }
                        withTimeout(10.seconds) {
                            while (counts.enteredInPlace + counts.leftForHolder + counts.handedToLoop == placedBefore) delay(1)
                        }
                        io.release.countDown()
                        handed.await()
                        written.await()
                    }
                    println("[core order] caller sends while the refused datagrams were unsent: ${io.overtaking.get()}")
                    assertEquals(0, io.overtaking.get(), "a caller sent the connection's datagrams ahead of ones the socket refused")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private fun bytes(payload: ByteArray) =
        BufferFactory.Default.allocate(payload.size.bytes).apply {
            writeBytes(payload)
            resetForRead()
        }

    private companion object {
        const val ECHO_BYTES = 1024
    }
}

/**
 * A socket io that, after [refuseNextLoopSend], answers the loop's next send as a full socket taking none of it, then
 * holds the loop's send of those datagrams again until [release]; it counts the sends other threads make from the
 * refusal until that retry is let through.
 */
private class RefusingLoopSend(
    private val real: DatagramBatchIo,
) : DatagramBatchIo by real {
    val retrying = CountDownLatch(1)
    val release = CountDownLatch(1)
    val overtaking = AtomicInteger()
    private val phase = AtomicInteger(SENDING)

    fun refuseNextLoopSend() = phase.set(ARMED)

    override fun send(batch: SendBatch): SendBatchResult {
        if (!Thread.currentThread().name.startsWith(LOOP_THREAD)) {
            if (phase.get() >= REFUSED) overtaking.incrementAndGet()
            return real.send(batch)
        }
        if (batch.pending == 0) return real.send(batch)
        if (phase.compareAndSet(ARMED, REFUSED)) return SendBatchResult.Partial(0, UdpError.WouldBlock)
        if (!phase.compareAndSet(REFUSED, HOLDING)) return real.send(batch)
        retrying.countDown()
        holdingALoopOnPurpose("the loop is held on purpose to force the order the test proves") { release.await(10, TimeUnit.SECONDS) }
        phase.set(SENDING)
        return real.send(batch)
    }

    private companion object {
        const val SENDING = 0
        const val ARMED = 1
        const val REFUSED = 2
        const val HOLDING = 3
    }
}
