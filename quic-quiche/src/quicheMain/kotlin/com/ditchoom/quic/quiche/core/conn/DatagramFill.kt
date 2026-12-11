package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.quic.RangeWriter
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.PastEndWriter
import com.ditchoom.quic.quiche.core.udp.heapIntoOf
import com.ditchoom.quic.quiche.core.udp.nativeBytes

/** The memory a slot holds for a datagram, which is its own answer, or how the connection's factory failed to make it. */
internal sealed interface Readied {
    /** The factory threw, or made memory without an address; the slot is as it was, and nothing is leaked. */
    class Failed(
        val failure: Throwable,
    ) : Readied
}

/**
 * A [PastEndWriter] over one slot's memory, made with it and used only by the slot's holder. Its address is the memory's
 * and its native size the room of the value being written, so a copy by address never passes the room.
 */
internal class SlotWriter private constructor(
    private val writer: PastEndWriter,
    override val nativeAddress: Long,
) : RangeWriter,
    WriteBuffer by writer,
    NativeMemoryAccess {
    constructor(memory: NativeBytes, factory: BufferFactory) : this(
        PastEndWriter(memory.owner, memory.capacity) { factory.allocate(it.bytes) },
        memory.address,
    )

    override val nativeSize: Long get() = writer.room().toLong()

    override fun writeRange(
        source: ReadBuffer,
        from: Int,
        length: Int,
    ) = writer.writeRange(source, from, length)

    /** Starts the next value, which may take [room] bytes, at most the memory's capacity. */
    fun restart(room: Int) = writer.restart(room)

    /** The bytes the value needs, as [PastEndWriter.needed] counts them. */
    fun needed(): Int = writer.needed()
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
            val bytes = made.bytes
            SlotMemory.Made(bytes, heapIntoOf(bytes.owner, bytes.address), SlotWriter(bytes, factory)).also { holds(it) }
        }
    }
}

/**
 * The holder of a slot copies the [length] remaining bytes of [payload] into its [memory], which [ready] made, and
 * answers [length]. [payload] is never written, so one payload may be sent by several threads at once.
 */
internal fun copied(
    memory: SlotMemory.Made,
    payload: ReadBuffer,
    length: Int,
): Int {
    if (length > 0) memory.bytes.copyIn(payload, length, memory.into)
    return length
}

/**
 * The holder of a slot encodes [value] with [encoder] into its [memory], which [ready] made for [room] bytes. Within
 * [room] it answers the datagram's length, where the encoder left the position; past it, the bytes the value needs,
 * none of them kept beyond [room]. [value] is only read; what [encoder] throws leaves unchanged.
 */
internal fun <T> encoded(
    memory: SlotMemory.Made,
    value: T,
    encoder: Encoder<T>,
    room: Int,
): Int {
    val writer = memory.writer
    writer.restart(room)
    encoder.encode(writer, value, EncodeContext.Empty)
    val needed = writer.needed()
    return if (needed > room) needed else writer.position()
}
