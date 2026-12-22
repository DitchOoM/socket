package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** The native memory a loop starts with, freed together if the start fails part way. */
internal class LoopAllocation(
    private val factory: BufferFactory,
) {
    private val made = ArrayList<NativeBytes>()

    /** [size] bytes, or [otherwise] when the factory's memory has no address. */
    inline fun need(
        size: Int,
        otherwise: () -> Nothing,
    ): NativeBytes =
        when (val a = NativeBytes.of(factory.allocate(size.bytes))) {
            is Addressed.Native -> a.bytes.also { made.add(it) }
            is Addressed.NotAddressable -> otherwise()
        }

    fun all(): List<NativeBytes> = made

    fun freed(answer: Placement<Nothing>): Placement<Nothing> {
        made.forEach { it.free() }
        made.clear()
        return answer
    }
}
