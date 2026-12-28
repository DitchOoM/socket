package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Poller
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.MemoryNotAddressable
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.nativeBytes

/**
 * What a loop starts with, its native memory and its poller, until the loop holds them itself ([handedOver]). [close] gives back what no loop
 * took, however the start ended: with an answer, or with what any step of it threw.
 */
internal class LoopAllocation(
    private val factory: BufferFactory,
) : AutoCloseable {
    private val made = ArrayList<NativeBytes>()
    private val pollers = ArrayList<Poller>(1)

    /** [size] bytes, or [otherwise] with the start's answer: the factory threw, or made memory without an address. */
    inline fun need(
        size: Int,
        otherwise: (Placement) -> Nothing,
    ): NativeBytes =
        when (val one = factory.nativeBytes(size)) {
            is MadeMemory.Made -> one.bytes.also { made.add(it) }
            is MadeMemory.Failed -> otherwise(refusalOf(one.failure))
        }

    private fun refusalOf(failure: Throwable): Placement =
        if (failure is MemoryNotAddressable) Placement.NotJdkMemory else Placement.MemoryRefused(Thrown(failure))

    fun all(): List<NativeBytes> = made

    /** [poller], opened for the loop. */
    fun holds(poller: Poller): Poller = poller.also { pollers.add(it) }

    /** The loop is made: its stop releases everything from now on. */
    fun handedOver() {
        made.clear()
        pollers.clear()
    }

    override fun close() {
        try {
            pollers.forEach { it.close() }
        } finally {
            made.forEach { it.free() }
            handedOver()
        }
    }
}
