package com.ditchoom.socket.quic

import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.outcome.Outcome

/**
 * Raw bytes as a value: a [ReadBuffer]'s remaining bytes, copied as they are. The source is read in place and never
 * moved, so one buffer may be sent by several callers at once. Its size is stated, as [SizedEncoder.encodedBytes].
 */
object Bytes : SizedEncoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.writeUnmoved(value)

    override fun encodedBytes(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = value.remaining()

    override fun sizeHint(
        value: ReadBuffer,
        context: EncodeContext,
    ): Int = value.remaining()
}

/**
 * Queues all of [bytes] or none, and returns at once: [QuicSendStream.trySend] of [bytes] with [Bytes]. [bytes] are read
 * in place and never moved. Past the bytes one value may take it is [com.ditchoom.outcome.TooLarge]: `send` takes any
 * length, in pieces.
 */
fun QuicSendStream.trySend(
    bytes: ReadBuffer,
    end: SendEnd = SendEnd.More,
): Outcome<Unit> = trySend(bytes, Bytes, end)

/**
 * Writes [source]'s remaining bytes at this buffer's position and moves only this buffer past them: by the writer's own
 * [RangeWriter.writeRange] when it has one, by address when both have one, from [source]'s heap array when it has one, else through a view of [source], which leaves [source]'s
 * position and limit as they were. A writer whose limit runs past its memory's [NativeMemoryAccess.nativeSize] (one that
 * counts what it cannot hold) is moved past bytes its memory cannot take without keeping them.
 */
internal fun WriteBuffer.writeUnmoved(source: ReadBuffer) {
    val length = source.remaining()
    if (length == 0) return
    if (this is RangeWriter) return writeRange(source, source.position(), length)
    val from = source.nativeMemoryAccess
    val to = nativeMemoryAccess
    val at = position()
    if (from != null && to != null && UnsafeMemory.isSupported && limit() - at >= length) {
        if (at.toLong() + length <= to.nativeSize) {
            UnsafeMemory.copyMemory(from.nativeAddress + source.position(), to.nativeAddress + at, length.toLong())
        }
        position(at + length)
        return
    }
    when (val heap = source.managedMemoryAccess) {
        null -> write(source.slice())
        else -> writeBytes(heap.backingArray, heap.arrayOffset + source.position(), length)
    }
}
