package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A session's slot ring under its one producer (the demux), its reader, and the session's end, each on its own thread,
 * model checked. The claims: a reader's block sees a whole datagram, never one being written or freed; datagrams are
 * taken oldest first; every datagram queued is taken, overwritten and counted, or still held; and once closed with
 * nobody inside, the memory has gone.
 */
class WebTransportDatagramRingLincheckTest {
    private val ring = SessionDatagramRing((DatagramQueueBound.of(2) as DatagramQueueBoundOf.Made).bound, BufferFactory.managed())
    private val next = AtomicInteger(1)
    private val queued = AtomicInteger(0)
    private val droppedNewest = AtomicInteger(0)
    private val taken = ConcurrentLinkedQueue<Int>()
    private val broken = ConcurrentLinkedQueue<String>()
    private val closed = AtomicInteger(0)

    /** Datagram n is n bytes long (1, 2, 3, ...), every byte n: a torn or reused slot shows as a mixed or short one. */
    @Operation
    fun offer() {
        val n = next.getAndIncrement()
        val datagram = BufferFactory.managed().allocate(n.bytes)
        repeat(n) { datagram.writeByte(n.toByte()) }
        datagram.resetForRead()
        when (ring.offer(datagram, SENDER)) {
            RingOffer.Queued -> queued.incrementAndGet()
            RingOffer.DroppedNewest -> droppedNewest.incrementAndGet()
            RingOffer.Closed -> Unit
        }
    }

    @Operation
    fun take() {
        ring.take({ lent, _ -> read(lent) }, { Unit }, { Unit })
    }

    @Operation
    fun close() {
        ring.close()
        closed.set(1)
    }

    private fun read(lent: ReadBuffer) {
        if (ring.isFreed) broken.add("a block ran on freed memory")
        val n = lent.remaining()
        for (i in 0 until n) if (lent.get(lent.position() + i).toInt() != n) broken.add("datagram $n is torn at byte $i")
        if (ring.isFreed) broken.add("the memory was freed while a block read it")
        taken.add(n)
    }

    @Validate
    fun everyDatagramIsWholeInOrderAndAccounted() {
        check(broken.isEmpty()) { broken.joinToString() }
        val order = taken.toList()
        check(order == order.sorted()) { "taken out of order: $order" }
        if (closed.get() == 1) {
            check(ring.isFreed) { "closed with nobody inside, the memory is still held" }
            return
        }
        while (ring.take({ lent, _ -> read(lent).let { true } }, { false }, { false })) Unit
        val evicted = ring.dropped - droppedNewest.get()
        check(queued.get().toLong() == taken.size + evicted) {
            "queued ${queued.get()}, taken ${taken.size}, overwritten $evicted"
        }
    }

    @Test
    fun theRingKeepsEveryDatagramWholeAndAccountedUnderItsProducerReaderAndClose() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(WebTransportDatagramRingLincheckTest::offer)
                        actor(WebTransportDatagramRingLincheckTest::offer)
                        actor(WebTransportDatagramRingLincheckTest::offer)
                    }
                    thread {
                        actor(WebTransportDatagramRingLincheckTest::take)
                        actor(WebTransportDatagramRingLincheckTest::take)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(WebTransportDatagramRingLincheckTest::offer)
                        actor(WebTransportDatagramRingLincheckTest::offer)
                    }
                    thread { actor(WebTransportDatagramRingLincheckTest::take) }
                    thread { actor(WebTransportDatagramRingLincheckTest::close) }
                }
            }.addCustomScenario {
                initial { actor(WebTransportDatagramRingLincheckTest::offer) }
                parallel {
                    thread {
                        actor(WebTransportDatagramRingLincheckTest::offer)
                        actor(WebTransportDatagramRingLincheckTest::offer)
                        actor(WebTransportDatagramRingLincheckTest::offer)
                    }
                    thread { actor(WebTransportDatagramRingLincheckTest::take) }
                }
            }.iterations(0)
            .invocationsPerIteration(5_000)
            .check(this::class)
    }
}
