package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ViewWrapper
import com.ditchoom.buffer.unwrapFully

/** Whether [MachineHarness] checks what a machine does with a slice of the lent bytes. */
public enum class Lending {
    /** A slice used after the call that took it breaks [ContractRule.LentAfterCall]. */
    Checked,

    /** Not checked, and nothing made for it: for a gate on what the machine itself allocates. */
    Unchecked,
}

/**
 * The lent bytes as the harness offers them: every read goes straight through, and a [slice] is lent for the call that takes it.
 * A slice read after that call is the layer below's memory read by a machine that held a view of it: [ContractRule.LentAfterCall].
 */
@OptIn(InternalBufferApi::class)
internal class LentInBytes(
    private val harness: MachineHarness,
    private val target: ReadBuffer,
) : ReadBuffer by target,
    ViewWrapper {
    /** The bytes themselves, as the real lane's lead to them: for code that hands them to the platform (zlib, a cipher). */
    override fun viewed(): ReadBuffer = target

    override fun slice(byteOrder: ByteOrder): ReadBuffer = LentSlice(harness, harness.callNumber, target.unwrapFully().slice(byteOrder))

    override fun slice(
        offset: Int,
        length: Int,
        byteOrder: ByteOrder,
    ): ReadBuffer = LentSlice(harness, harness.callNumber, target.unwrapFully().slice(offset, length, byteOrder))
}

/** A slice of the lent bytes: every access checks that the call that took it is still the one running. */
@OptIn(InternalBufferApi::class)
internal class LentSlice(
    private val harness: MachineHarness,
    private val call: Int,
    private val inner: ReadBuffer,
) : ReadBuffer,
    ViewWrapper {
    override fun viewed(): ReadBuffer = bytes

    private val bytes: ReadBuffer
        get() {
            if (harness.callNumber != call) {
                harness.violation(
                    ContractRule.LentAfterCall,
                    "a slice of the lent bytes taken in call $call was used in call ${harness.callNumber}: keep bytes with Inlet.keep",
                )
            }
            return inner
        }

    override val byteOrder: ByteOrder get() = inner.byteOrder

    override fun setLimit(limit: Int) = bytes.setLimit(limit)

    override fun limit(): Int = bytes.limit()

    override fun position(): Int = bytes.position()

    override fun position(newPosition: Int) = bytes.position(newPosition)

    override fun resetForRead() = bytes.resetForRead()

    override fun readByte(): Byte = bytes.readByte()

    override fun get(index: Int): Byte = bytes[index]

    override fun slice(byteOrder: ByteOrder): ReadBuffer = LentSlice(harness, call, bytes.unwrapFully().slice(byteOrder))

    override fun slice(
        offset: Int,
        length: Int,
        byteOrder: ByteOrder,
    ): ReadBuffer = LentSlice(harness, call, bytes.unwrapFully().slice(offset, length, byteOrder))

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readByteArray(size: Int): ByteArray = bytes.readByteArray(size)

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readInto(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ) = bytes.readInto(dst, offset, length)

    override fun readShort(): Short = bytes.readShort()

    override fun getShort(index: Int): Short = bytes.getShort(index)

    override fun readInt(): Int = bytes.readInt()

    override fun getInt(index: Int): Int = bytes.getInt(index)

    override fun readLong(): Long = bytes.readLong()

    override fun getLong(index: Int): Long = bytes.getLong(index)

    override fun indexOf(byte: Byte): Int = bytes.indexOf(byte)
}
