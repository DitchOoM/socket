package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.append
import com.ditchoom.http.h3.capsule
import kotlin.test.Test
import kotlin.test.assertEquals

/** The six session flow-control capsules are consumed by length and reported, never acted on. */
class WebTransportFlowControlCapsuleTests {
    private fun capsulesOf(vararg ints: Int): StreamProcessor {
        val processor =
            StreamProcessor.create(
                BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = BufferFactory.deterministic()),
                ByteOrder.BIG_ENDIAN,
            )
        val buffer = BufferFactory.deterministic().allocate((ints.size.coerceAtLeast(1)).bytes)
        for (b in ints) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        processor.append(buffer)
        return processor
    }

    /** `type` as a 4-byte varint (all six types fit in 30 bits), then Length 1 and a one-byte value. */
    private fun capsule(type: Long): IntArray =
        intArrayOf(
            0x80 or ((type shr 24) and 0x3F).toInt(),
            ((type shr 16) and 0xFF).toInt(),
            ((type shr 8) and 0xFF).toInt(),
            (type and 0xFF).toInt(),
            0x01,
            0x07,
        )

    private val sixTypes =
        listOf(
            WebTransportWire.WT_MAX_STREAMS_BIDI,
            WebTransportWire.WT_MAX_STREAMS_UNI,
            WebTransportWire.WT_MAX_DATA,
            WebTransportWire.WT_DATA_BLOCKED,
            WebTransportWire.WT_STREAMS_BLOCKED_BIDI,
            WebTransportWire.WT_STREAMS_BLOCKED_UNI,
        )

    @Test
    fun typeConstants_matchTheDraft() {
        assertEquals(
            listOf(0x190B4D3FL, 0x190B4D40L, 0x190B4D3DL, 0x190B4D41L, 0x190B4D43L, 0x190B4D44L),
            sixTypes,
        )
    }

    @Test
    fun eachOfTheSix_isSkippedByLength_andParsingStaysAligned() {
        for (type in sixTypes) {
            // The flow-control capsule, then a drain capsule: the drain only parses if the first was fully consumed.
            val processor = capsulesOf(*capsule(type), 0x80, 0x00, 0x78, 0xae, 0x00)
            assertEquals(CapsuleParse.FlowControlSkipped(type), WebTransportWire.nextCapsule(processor), "0x${type.toString(16)}")
            assertEquals(CapsuleParse.Drain, WebTransportWire.nextCapsule(processor))
            assertEquals(CapsuleParse.NeedMore, WebTransportWire.nextCapsule(processor))
        }
    }

    @Test
    fun anIncompleteFlowControlCapsule_waits() {
        val whole = capsule(WebTransportWire.WT_MAX_DATA)
        assertEquals(CapsuleParse.NeedMore, WebTransportWire.nextCapsule(capsulesOf(*whole.copyOf(whole.size - 1))))
    }

    @Test
    fun aNeighbouringUnknownType_isStillJustSkipped() {
        val processor = capsulesOf(*capsule(WebTransportWire.WT_MAX_STREAMS_BIDI + 0x10))
        assertEquals(CapsuleParse.Skipped, WebTransportWire.nextCapsule(processor))
    }
}
