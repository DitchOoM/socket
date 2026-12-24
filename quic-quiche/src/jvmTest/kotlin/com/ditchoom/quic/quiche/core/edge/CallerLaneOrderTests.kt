package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.MonotonicClock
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A connection's datagrams reach the network in the order it wrote them, so in packet-number order: what the loop
 * writes after a caller's lane was refused never leaves ahead of that lane, even when the socket regains room between
 * the loop's send of the lane and its send of its own batch.
 */
class CallerLaneOrderTests {
    /** Loops whose sockets lend callers lanes, whatever this host's own rule. */
    private val loops = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /**
     * A caller's in-place send is refused and its lane handed to the loop; the loop is held at the start of a pass
     * meanwhile, so the caller finds the connection free. The loop's send of that lane is held, and
     * meanwhile a main-thread write is placed for the loop, so the loop writes later datagrams of the same connection.
     * The lane is refused again in the pass that holds those datagrams, and the socket takes everything after: the
     * lane's datagrams must still leave first.
     */
    @Test
    fun theLoopNeverSendsAheadOfALanesDatagramsWhenTheSocketRegainsRoomMidServe() =
        recordedBlocking {
            skipOnMissingNativeLib(CallerLaneOrderTests::class) {
                withEchoServer(realClock) { port ->
                    val held = arrayOfNulls<LaneRefusingIo>(1)
                    val client = connectCore(realClock, port, loops = loops) { LaneRefusingIo(it).also { io -> held[0] = io } }
                    val io = held[0]!!
                    val counts = client.conn.counts
                    val payload = Random(13).nextBytes(ECHO_BYTES)
                    withContext(Dispatchers.Default) {
                        val stream = client.connection.openStream()
                        assertContentEquals(payload, echoOver(stream, payload), "the first echo")
                        // The loop's next pass is held where it begins, before it reads the socket: out of the
                        // connection, so the caller's work enters it and sends in place, whatever this host's timing.
                        val loopHeld = CountDownLatch(1)
                        val loopGoes = CountDownLatch(1)
                        client.loop.port.arm(MonotonicClock.now()) {
                            loopHeld.countDown()
                            holdingALoopOnPurpose("the loop's pass is held where it begins to force the order of the lane's datagrams") {
                                loopGoes.await(10, TimeUnit.SECONDS)
                            }
                        }
                        try {
                            assertTrue(loopHeld.await(10, TimeUnit.SECONDS), "the loop's pass is held before it reads")
                            io.refuseNextCallerSend()
                            val first = async { client.conn.submit(SendsFromInside(stream.streamId, bytes(payload)), CallerPlace.MayEnter) }
                            assertTrue(
                                io.laneRefused.await(10, TimeUnit.SECONDS),
                                "the caller sent in place and the socket refused its lane: entered=${counts.enteredInPlace} " +
                                    "left for the holder=${counts.leftForHolder} handed to the loop=${counts.handedToLoop}",
                            )
                            loopGoes.countDown()
                            first.await()
                        } finally {
                            loopGoes.countDown()
                        }
                        assertTrue(io.loopAtLane.await(10, TimeUnit.SECONDS), "the loop sends the refused lane, held")
                        val leftBefore = counts.leftForHolder
                        val handedBefore = counts.handedToLoop
                        val later = async { withContext(MainCaller) { stream.writeFully(bytes(payload), 10.seconds) } }
                        withTimeout(10.seconds) {
                            while (counts.leftForHolder == leftBefore && counts.handedToLoop == handedBefore) delay(1)
                        }
                        // Inside already, the loop writes the later datagrams in this pass; else in the next, whose
                        // send of the lane is refused once more.
                        io.release(if (counts.leftForHolder != leftBefore) 0 else 1)
                        later.await()
                    }
                    println("[core order] sends that left ahead of the refused lane: ${io.overtaking.get()}; ${io.order}")
                    assertEquals(0, io.overtaking.get(), "datagrams the loop wrote later left ahead of the refused lane: ${io.order}")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private fun bytes(payload: ByteArray) =
        BufferFactory.deterministic().allocate(payload.size.bytes).apply {
            writeBytes(payload)
            resetForRead()
        }

    private companion object {
        const val ECHO_BYTES = 1024
    }
}

/**
 * A socket io that, after [refuseNextCallerSend], refuses a caller's next send as a full socket taking none of it; holds
 * the loop's first send of that lane until [release], refuses it and as many further sends of it as [release] says, and
 * then takes everything. It counts the sends that took datagrams ahead of the lane's, and names each send in [order].
 */
private class LaneRefusingIo(
    private val real: DatagramBatchIo,
) : DatagramBatchIo by real {
    val laneRefused = CountDownLatch(1)
    val loopAtLane = CountDownLatch(1)
    val overtaking = AtomicInteger()
    val order = ConcurrentLinkedQueue<String>()
    private val released = CountDownLatch(1)
    private val refusalsLeft = AtomicInteger()
    private val phase = AtomicInteger(SENDING)
    private val lane = AtomicReference<Any>(this)

    fun refuseNextCallerSend() = phase.set(ARMED)

    /** Lets the held send of the lane go, refused, with [more] refusals of it after. */
    fun release(more: Int) {
        refusalsLeft.set(more)
        released.countDown()
    }

    override fun send(batch: SendBatch): SendBatchResult {
        if (batch.pending == 0) return real.send(batch)
        val onLoop = Thread.currentThread().name.startsWith(LOOP_THREAD)
        if (!onLoop && phase.compareAndSet(ARMED, LANE_WAITS)) {
            lane.set(batch)
            laneRefused.countDown()
            order.add("caller lane ${batch.lane} refused")
            return SendBatchResult.Partial(0, UdpError.WouldBlock)
        }
        if (phase.get() != LANE_WAITS) return real.send(batch)
        if (batch !== lane.get()) {
            overtaking.incrementAndGet()
            order.add("${if (onLoop) "loop" else "caller"} batch ${batch.lane} sent")
            return real.send(batch)
        }
        if (loopAtLane.count > 0) {
            loopAtLane.countDown()
            holdingALoopOnPurpose("the loop is held at the refused lane's send to force the order of the datagrams") {
                released.await(10, TimeUnit.SECONDS)
            }
            order.add("lane refused, held")
            return SendBatchResult.Partial(0, UdpError.WouldBlock)
        }
        if (refusalsLeft.getAndDecrement() > 0) {
            order.add("lane refused")
            return SendBatchResult.Partial(0, UdpError.WouldBlock)
        }
        phase.set(SENDING)
        order.add("lane sent")
        return real.send(batch)
    }

    private companion object {
        const val SENDING = 0
        const val ARMED = 1
        const val LANE_WAITS = 2
    }
}
