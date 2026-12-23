package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bufferEquals
import com.ditchoom.buffer.bufferHashCode

/** [memory], a slice of what [piece] holds in its opening [turn], as whoever sliced the piece may use it: until the piece goes back. */
internal fun pieceView(
    piece: KeptSlice,
    turn: Int,
    memory: PlatformBuffer,
): PlatformBuffer =
    when (memory) {
        is NativeMemoryAccess -> NativePieceView(piece, turn, memory, memory)
        else -> PieceView(piece, turn, memory)
    }

/**
 * A slice of a received piece. It holds nothing, so nobody has to give it back, and every way to its bytes asks first whether the piece is
 * still held: once it went back, its memory is another read's, and this throws [HeldAfterRelease] as a released buffer does.
 *
 * It delegates nothing to [memory] by itself: an operation that is not written here is [PlatformBuffer]'s own, made of the ones that are.
 */
@OptIn(InternalBufferApi::class)
internal open class PieceView(
    private val piece: KeptSlice,
    private val turn: Int,
    private val memory: PlatformBuffer,
) : PlatformBuffer,
    BufferWrapper {
    private val bytes: PlatformBuffer
        get() {
            checkHeld()
            return memory
        }

    protected fun checkHeld() = piece.checkStill(turn)

    /** The bytes themselves, for code that hands them to the platform. */
    override fun wrapped(): PlatformBuffer = bytes

    override val generation: Int get() = memory.generation

    override val capacity: Int get() = memory.capacity

    override val byteOrder: ByteOrder get() = memory.byteOrder

    override fun limit(): Int = memory.limit()

    override fun position(): Int = memory.position()

    override fun setLimit(limit: Int) = bytes.setLimit(limit)

    override fun position(newPosition: Int) = bytes.position(newPosition)

    override fun slice(byteOrder: ByteOrder): PlatformBuffer = pieceView(piece, turn, bytes.slice(byteOrder))

    override fun slice(
        offset: Int,
        length: Int,
        byteOrder: ByteOrder,
    ): PlatformBuffer = pieceView(piece, turn, bytes.slice(offset, length, byteOrder))

    override fun resetForRead() = bytes.resetForRead()

    override fun readByte(): Byte = bytes.readByte()

    override fun get(index: Int): Byte = bytes[index]

    override fun readShort(): Short = bytes.readShort()

    override fun readInt(): Int = bytes.readInt()

    override fun readLong(): Long = bytes.readLong()

    override fun readFloat(): Float = bytes.readFloat()

    override fun readDouble(): Double = bytes.readDouble()

    override fun getUnchecked(index: Int): Byte = bytes.getUnchecked(index)

    override fun getShort(index: Int): Short = bytes.getShort(index)

    override fun getInt(index: Int): Int = bytes.getInt(index)

    override fun getLong(index: Int): Long = bytes.getLong(index)

    override fun getLongUnchecked(index: Int): Long = bytes.getLongUnchecked(index)

    override fun getFloat(index: Int): Float = bytes.getFloat(index)

    override fun getDouble(index: Int): Double = bytes.getDouble(index)

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readByteArray(size: Int): ByteArray = bytes.readByteArray(size)

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readInto(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ) = bytes.readInto(dst, offset, length)

    override fun contentEquals(other: ReadBuffer): Boolean = bytes.contentEquals(other)

    override fun mismatch(other: ReadBuffer): Int = bytes.mismatch(other)

    override fun indexOf(byte: Byte): Int = bytes.indexOf(byte)

    override fun resetForWrite() = bytes.resetForWrite()

    override fun writeByte(byte: Byte): WriteBuffer = writing { it.writeByte(byte) }

    @Suppress("NoByteArrayInProd") // WriteBuffer's own signature
    override fun writeBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): WriteBuffer = writing { it.writeBytes(bytes, offset, length) }

    override fun writeShort(short: Short): WriteBuffer = writing { it.writeShort(short) }

    override fun writeInt(int: Int): WriteBuffer = writing { it.writeInt(int) }

    override fun writeLong(long: Long): WriteBuffer = writing { it.writeLong(long) }

    override fun writeFloat(float: Float): WriteBuffer = writing { it.writeFloat(float) }

    override fun writeDouble(double: Double): WriteBuffer = writing { it.writeDouble(double) }

    override fun set(
        index: Int,
        byte: Byte,
    ): WriteBuffer = writing { it.set(index, byte) }

    override fun set(
        index: Int,
        short: Short,
    ): WriteBuffer = writing { it.set(index, short) }

    override fun set(
        index: Int,
        int: Int,
    ): WriteBuffer = writing { it.set(index, int) }

    override fun set(
        index: Int,
        long: Long,
    ): WriteBuffer = writing { it.set(index, long) }

    override fun set(
        index: Int,
        float: Float,
    ): WriteBuffer = writing { it.set(index, float) }

    override fun set(
        index: Int,
        double: Double,
    ): WriteBuffer = writing { it.set(index, double) }

    override fun write(buffer: ReadBuffer) = bytes.write(buffer)

    override fun write(
        source: ReadBuffer,
        sourceOffset: Int,
        length: Int,
    ) = bytes.write(source, sourceOffset, length)

    override fun fill(value: Byte): WriteBuffer = writing { it.fill(value) }

    override fun moveWithin(
        from: Int,
        to: Int,
        length: Int,
    ) = bytes.moveWithin(from, to, length)

    override fun xorMask(
        mask: Int,
        maskOffset: Int,
    ) = bytes.xorMask(mask, maskOffset)

    override fun xorMaskCopy(
        source: ReadBuffer,
        mask: Int,
        maskOffset: Int,
    ) = bytes.xorMaskCopy(source, mask, maskOffset)

    override fun equals(other: Any?): Boolean = bufferEquals(this, other)

    override fun hashCode(): Int = bufferHashCode(this)

    private inline fun writing(write: (PlatformBuffer) -> Unit): WriteBuffer {
        write(bytes)
        return this
    }
}

/** A [PieceView] of native memory: its address is as good as its bytes, and asked for in the same way. */
internal class NativePieceView(
    piece: KeptSlice,
    turn: Int,
    memory: PlatformBuffer,
    private val native: NativeMemoryAccess,
) : PieceView(piece, turn, memory),
    NativeMemoryAccess {
    override val nativeAddress: Long
        get() {
            checkHeld()
            return native.nativeAddress
        }

    override val nativeSize: Long get() = native.nativeSize
}
