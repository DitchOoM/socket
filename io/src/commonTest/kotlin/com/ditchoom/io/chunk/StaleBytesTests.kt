package com.ditchoom.io.chunk

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The buffers a value is encoded into are reused, and hold what an earlier user left: a value an encoder skips bytes of
 * must go out with zeros there.
 */
class StaleBytesTests {
    private val stale = 0x5A.toByte()
    private val staging = Staging(BufferPool.io)

    /** The staging pool holds a buffer another link filled with [stale]. */
    private fun dirtied() {
        val buffer = staging.take(1_000)
        repeat(buffer.capacity) { buffer.writeByte(stale) }
        staging.giveBack(buffer)
    }

    private fun bytes(buffer: ReadBuffer): List<Byte> = List(buffer.remaining()) { buffer.readByte() }

    /** Writes `1`, skips [skip] bytes by a seek, then writes `2`; its size is [wire]. */
    private class Skipping(
        private val skip: Int,
        private val wire: WireSize,
    ) : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
            buffer.position(buffer.position() + skip)
            buffer.writeByte(2)
        }

        override fun wireSize(
            value: Unit,
            context: EncodeContext,
        ): WireSize = wire
    }

    /** Writes a byte at an absolute index past the position, then one at the position. */
    private object SetsPast : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
            buffer.set(6, 9.toByte())
            buffer.position(7)
        }
    }

    @Test
    fun anEncoderThatWritesPastTheSizeItCalledExactSendsZerosThereToo() {
        dirtied()
        val sent = staging.encoded(Unit, Skipping(8, WireSize.exact(2.bytes)))
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 0, 0, 0, 2), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun aValueWrittenBeforeARewindIsKeptByASeekOverIt() {
        dirtied()
        val sent =
            staging.encoded(
                Unit,
                object : Encoder<Unit> {
                    override fun encode(
                        buffer: WriteBuffer,
                        value: Unit,
                        context: EncodeContext,
                    ) {
                        buffer.writeInt(0x01020304)
                        buffer.resetForWrite()
                        buffer.writeByte(9)
                        buffer.position(6)
                    }
                },
            )
        assertEquals(listOf<Byte>(9, 2, 3, 4, 0, 0), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun aSeekForwardIsSentAsZerosWithAnExactSize() {
        dirtied()
        val sent = staging.encoded(Unit, Skipping(8, WireSize.exact(10.bytes)))
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 0, 0, 0, 2), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun aSeekForwardIsSentAsZerosWithAnUnknownSize() {
        dirtied()
        val sent = staging.encoded(Unit, Skipping(8, WireSize.atLeast(ByteCount.ZERO)))
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 0, 0, 0, 2), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun aSeekBeyondTheFirstGuessIsSentAsZeros() {
        dirtied()
        val sent = staging.encoded(Unit, Skipping(9_000, WireSize.atLeast(ByteCount.ZERO)))
        assertEquals(listOf<Byte>(1) + List(9_000) { 0.toByte() } + 2.toByte(), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun aByteSetPastThePositionIsSentWithZerosBetween() {
        dirtied()
        val sent = staging.encoded(Unit, SetsPast)
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 9), bytes(sent))
        staging.giveBack(sent)
    }

    /** Sets a long and an int past the position, writes one byte, and ends before the sets. */
    private object WideSetsPastTheEnd : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
            buffer[20] = 0x1122334455667788L
            buffer[40] = 0x0A0B0C0D
            buffer[60] = 0x0E0F.toShort()
        }
    }

    @Test
    fun bytesSetPastWhereAValueEndedAreNeverSentByALaterValue() {
        dirtied()
        staging.giveBack(staging.encoded(Unit, WideSetsPastTheEnd))
        val sent = staging.encoded(Unit, Skipping(70, WireSize.atLeast(ByteCount.ZERO)))
        assertEquals(listOf<Byte>(1) + List(70) { 0.toByte() } + 2.toByte(), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun aWideSetPastThePositionLeavesZerosBetween() {
        dirtied()
        val sent =
            staging.encoded(
                Unit,
                object : Encoder<Unit> {
                    override fun encode(
                        buffer: WriteBuffer,
                        value: Unit,
                        context: EncodeContext,
                    ) {
                        buffer.writeByte(1)
                        buffer[5] = 0x0102030405060708L
                        buffer.position(13)
                    }
                },
            )
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun anEncoderThatThrowsMidwayLeavesNothingForTheNextValue() {
        dirtied()
        val thrown =
            runCatching {
                staging.encoded(
                    Unit,
                    object : Encoder<Unit> {
                        override fun encode(
                            buffer: WriteBuffer,
                            value: Unit,
                            context: EncodeContext,
                        ) {
                            buffer.writeByte(7)
                            buffer[30] = 7
                            error("midway")
                        }
                    },
                )
            }
        assertEquals("midway", thrown.exceptionOrNull()?.message)
        val sent = staging.encoded(Unit, Skipping(40, WireSize.atLeast(ByteCount.ZERO)))
        assertEquals(listOf<Byte>(1) + List(40) { 0.toByte() } + 2.toByte(), bytes(sent))
        staging.giveBack(sent)
    }

    @Test
    fun anOverflowRetrySendsZerosInTheSkippedBytes() {
        dirtied()
        val sent = staging.encoded(Unit, Skipping(20_000, WireSize.exact(2.bytes)))
        assertEquals(listOf<Byte>(1) + List(20_000) { 0.toByte() } + 2.toByte(), bytes(sent))
        staging.giveBack(sent)
    }
}
