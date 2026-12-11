package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.MemoryNotAddressable
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * quiche reads a connection's datagrams in the order its socket received them, whoever is inside when each arrives: one
 * the loop copied for a caller inside reaches quiche before the next, even when that caller left before the loop could
 * hand it the copy, and the loop entered for the next. The caller leaves while the loop makes the first copy's memory,
 * on each path a copy takes it: a copy slot made on use, and memory of its own from the connection's factory.
 */
class ReceiveOrderTests {
    /** Once [arm]ed, one receive returns a datagram of [FIRST] bytes then one of [SECOND]; nothing otherwise. */
    private class TwoArrive : DatagramBatchIo by FakeIo() {
        @Volatile var armed = false

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            if (!armed) return ReceiveBatchResult.Nothing
            armed = false
            for (length in listOf(FIRST, SECOND)) into.received(into.take() as ReceiveBuffer, length, PEER, ArrivedOn.Unreported)
            return ReceiveBatchResult.Got
        }
    }

    /** Runs [during] the first time it is [run], before that call returns; counts every [run]. */
    private class Once(
        private val during: () -> Unit,
    ) {
        val runs = AtomicInteger()

        fun run() {
            if (runs.getAndIncrement() == 0) during()
        }
    }

    /** Network memory; making the memory of its own a copy of [FIRST] takes runs [hook]. */
    private class Hooked(
        private val hook: Once,
    ) : BufferFactory by BufferFactory.Default {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (size == FIRST.bytes) hook.run()
            return BufferFactory.Default.allocate(size, byteOrder)
        }
    }

    /** Runs inside on a caller's thread: says it is inside, then waits to be let go. */
    private class Parked(
        private val inside: CountDownLatch,
        private val letGo: CountDownLatch,
    ) : ConnWork() {
        override fun run(inside: Inside) {
            this.inside.countDown()
            letGo.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        override fun gone(end: ConnEnd) = Unit
    }

    @Test
    fun aDatagramCopiedIntoASlotMadeForACallerThatLeftReachesQuicheBeforeTheNextOne() =
        theCallerLeavesWhileTheLoopMakesTheFirstCopysMemory { hook ->
            // No slot made with the loop: the first copy's slot is made on use, and the caller leaves while it is.
            ConnMemory(
                testLoopMemory(copies = 0, more = { hook.run().let { MadeMemory.Made(nativeBytes(1_500)) } }),
                BufferFactory.Default,
                nativeBytes(255),
            )
        }

    @Test
    fun aDatagramCopiedIntoMemoryOfItsOwnForACallerThatLeftReachesQuicheBeforeTheNextOne() =
        theCallerLeavesWhileTheLoopMakesTheFirstCopysMemory { hook ->
            // No slot's memory can be made: the first copy takes memory of its own, and the caller leaves while it does.
            ConnMemory(
                testLoopMemory(copies = 0, more = { MadeMemory.Failed(MemoryNotAddressable()) }),
                Hooked(hook),
                nativeBytes(255),
            )
        }

    /**
     * A caller is inside, then the loop reads [FIRST] and [SECOND] in one pass: it copies [FIRST] for the caller, which
     * leaves while the loop makes that copy's memory ([memory]'s [Once] runs then), so the loop enters for [SECOND].
     */
    private fun theCallerLeavesWhileTheLoopMakesTheFirstCopysMemory(memory: (Once) -> ConnMemory) {
        val api = StubQuicheApi()
        val read = CopyOnWriteArrayList<Int>()
        api.onConnRecv = { length -> if (length == FIRST || length == SECOND) read += length }
        val inside = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val left = CountDownLatch(1)
        val hook =
            Once {
                letGo.countDown()
                assertTrue(left.await(WAIT_SECONDS, TimeUnit.SECONDS), "the caller left while the loop made the copy's memory")
            }
        val io = TwoArrive()
        val rig =
            ConnRig(
                api,
                io = io,
                lanes =
                    CallerLanes.Of(
                        FixedPool(1) { CallerSend(it, SendBatch(nativeBytes(1_500), BatchLimits(1, 1_500), lane = it + 1)) },
                    ),
                memory = memory(hook),
            )
        val caller =
            thread {
                rig.conn.submit(Parked(inside, letGo), CallerPlace.MayEnter)
                left.countDown()
            }
        assertTrue(inside.await(WAIT_SECONDS, TimeUnit.SECONDS), "the caller entered in place")
        io.armed = true
        rig.pass(START + STEP)
        caller.join(WAIT_SECONDS * MILLIS)
        assertEquals(false, caller.isAlive, "the caller left")
        assertTrue(hook.runs.get() >= 1, "the loop made the first copy's memory while the caller was inside")
        assertEquals(1L, rig.counts.enteredInPlace, "the caller entered in place: read $read")
        assertEquals(listOf(FIRST, SECOND), read.toList(), "quiche read the datagrams in the order they arrived, in the pass")
        assertEquals(2L, rig.counts.datagramsCopied, "the first was copied for the caller, the second behind it: read $read")
    }

    private companion object {
        const val FIRST = 100
        const val SECOND = 200
        const val START = 1_000_000L
        const val STEP = 1_000_000L
        const val WAIT_SECONDS = 10L
        const val MILLIS = 1_000L
        val PEER = PathKey(4, 443, 0L, 0x7F000001L)
    }
}
