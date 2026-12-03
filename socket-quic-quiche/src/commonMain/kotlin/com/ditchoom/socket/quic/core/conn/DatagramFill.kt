package com.ditchoom.socket.quic.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.core.time.LoopClock
import com.ditchoom.socket.quic.core.udp.MadeMemory
import com.ditchoom.socket.quic.core.udp.heapIntoOf
import com.ditchoom.socket.quic.core.udp.nativeBytes

/** The memory a slot holds for a datagram, which is its own answer, or how the connection's factory failed to make it. */
internal sealed interface Readied {
    /** The factory threw, or made memory without an address; the slot is as it was, and nothing is leaked. */
    class Failed(
        val failure: Throwable,
    ) : Readied
}

/**
 * The holder of this slot makes sure it has memory for [needed] bytes. New memory, when the slot's is missing or too
 * small, is made before the old is let go, so a factory that fails leaves the slot as it was.
 */
internal fun DatagramSlot.ready(
    factory: BufferFactory,
    needed: Int,
): Readied {
    val held = memory
    if (held is SlotMemory.Made && held.bytes.capacity >= needed) return held
    return when (val made = factory.nativeBytes(maxOf(needed, DATAGRAM_ROOM))) {
        is MadeMemory.Failed -> Readied.Failed(made.failure)
        is MadeMemory.Made -> {
            if (held is SlotMemory.Made) held.bytes.free()
            SlotMemory.Made(made.bytes, heapIntoOf(made.bytes.owner, made.bytes.address)).also { holds(it) }
        }
    }
}

/**
 * The holder of this slot copies the [prefixLength] remaining bytes of [prefix] and then the [length] remaining bytes of
 * [payload] into its [memory], which [ready] made, stamped with [clock]'s time. Neither buffer is ever written, so one
 * prefix or payload may be sent by several threads at once.
 */
internal fun DatagramSlot.fill(
    memory: SlotMemory.Made,
    clock: LoopClock,
    prefix: ReadBuffer,
    prefixLength: Int,
    payload: ReadBuffer,
    length: Int,
) {
    val bytes = memory.bytes
    if (prefixLength > 0) bytes.copyIn(prefix, prefixLength, memory.into)
    if (length > 0) bytes.copyIn(payload, length, memory.into, prefixLength)
    carries(prefixLength + length, clock.now())
}
