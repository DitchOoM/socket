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
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How many datagrams a read finds is the network's timing. A read that finds more than any before it costs nothing more: what a link keeps
 * per batch size is made for every size at its first pass, and not when a size first turns up.
 */
class LinkBatchSizeAllocationTest {
    @Test
    fun aBatchLargerThanAnyBeforeItAllocatesNothing() {
        val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), BufferFactory.deterministic())
        val hearer = LinkRig(openOn(engine, specOf(loopback4(), batching = UdpBatching.Newest)), slots = SLOTS)
        val speaker = LinkRig(openOn(engine, specOf(loopback4())), slots = SLOTS)
        try {
            val costs = LinkedHashMap<Int, Long>()
            for (size in 1..SLOTS) {
                repeat(size) { speaker.queue(hearer.local, bytesOf(it)) }
                speaker.flush()
                var heard = 0
                var bytes = 0L
                while (heard < size) {
                    lateinit var result: ReceiveResult
                    bytes += AllocationWindows.bytesOf { result = hearer.link.receive(hearer.inbox) }
                    when (val r = result) {
                        is ReceiveResult.Got -> heard += r.count
                        is ReceiveResult.Backlog -> heard += r.count
                        ReceiveResult.Empty -> hearer.awaitReadable()
                        else -> error("receive: $r")
                    }
                }
                if (size > 1) costs[size] = bytes
            }
            assertEquals(emptyMap(), costs.filterValues { it > 0L }, "bytes by batch size, after the first pass")
        } finally {
            hearer.close()
            speaker.close()
        }
    }

    private companion object {
        const val SLOTS = 48
    }
}
