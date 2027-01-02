@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    InternalQnetApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How many datagrams a read finds is the network's timing. A read that finds more than any before it costs nothing more: what a link keeps
 * per batch size is made for every size at its first pass, and not when a size first turns up.
 */
class LinkBatchSizeAllocationTest {
    /** The cheapest of several sweeps, each over a link of its own: a size that costs does so in every one, and the JVM's own warm-up in one. */
    @Test
    fun aBatchLargerThanAnyBeforeItAllocatesNothing() {
        val sweeps = List(SWEEPS) { sweep() }
        val cheapest = (2..SLOTS).associateWith { size -> AllocationWindows.smallest(sweeps.map { it.getValue(size) }) }
        assertEquals(emptyMap(), cheapest.filterValues { it > 0L }, "bytes by batch size, after a link's first pass")
    }

    /** What each batch size cost a new link, the sizes rising by one. */
    private fun sweep(): Map<Int, AllocationWindows.Round> {
        val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic())
        val hearer = LinkRig(openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest)), slots = SLOTS)
        val speaker = LinkRig(openOn(engine, specOf(loopback4())), slots = SLOTS)
        try {
            return (1..SLOTS).associateWith { size -> pass(hearer, speaker, size) }
        } finally {
            hearer.close()
            speaker.close()
        }
    }

    private fun pass(
        hearer: LinkRig,
        speaker: LinkRig,
        size: Int,
    ): AllocationWindows.Round {
        repeat(size) { speaker.queue(hearer.local, bytesOf(it)) }
        speaker.flush()
        var heard = 0
        return AllocationWindows.roundOn {
            while (heard < size) {
                lateinit var result: ReceiveResult
                it.measure { result = hearer.link.receive(hearer.inbox) }
                when (val r = result) {
                    is ReceiveResult.Got -> heard += r.count
                    is ReceiveResult.Backlog -> heard += r.count
                    ReceiveResult.Empty -> hearer.awaitReadable()
                    else -> error("receive: $r")
                }
            }
        }
    }

    private companion object {
        const val SLOTS = 48
        const val SWEEPS = 4
    }
}
