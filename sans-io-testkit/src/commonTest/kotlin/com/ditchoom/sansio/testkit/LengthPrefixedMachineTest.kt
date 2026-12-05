package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.Limit
import com.ditchoom.sansio.LimitExceeded
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Next
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Builds `[u16 length][body]` frames, body bytes 0x10, 0x11, … */
internal fun frames(vararg bodyLengths: Int): ReadBuffer {
    val size = bodyLengths.sumOf { LengthPrefixed.HEADER_BYTES + it }
    val b = BufferFactory.managed().allocate(size)
    var next = 0x10
    for (n in bodyLengths) {
        b.writeShort(n.toShort())
        repeat(n) { b.writeByte((next++ and 0xff).toByte()) }
    }
    b.resetForRead()
    return b
}

internal const val LIMIT = 64
internal val IDLE = 30.seconds

/** The sample machine against the whole contract: every inherited test is a rule. */
class LengthPrefixedContractTest : ContractSuite() {
    override fun machine(log: EventLog): Machine = LengthPrefixedMachine(LIMIT, IDLE.inWholeNanoseconds, LoggedEvents(log))

    // Frames of 3, 0, 1 and 7 body bytes: a split lands in every header, every body and on every boundary.
    override val transcript: ReadBuffer = frames(3, 0, 1, 7)

    override val frameEnds: IntArray = intArrayOf(5, 7, 10, 19)

    override val oversizedHeader: ReadBuffer = frames(LIMIT + 1).also { it.setLimit(LengthPrefixed.HEADER_BYTES) }

    // The sample has no failure type of its own; the one sans-io failure it relates to is a too-large local limit.
    override val failures: List<Failure> = listOf(LimitExceeded(Limit.MessageBytes, LIMIT + 1L, LIMIT.toLong()))
}

/** The sample's own behaviour, beyond the contract. */
class LengthPrefixedMachineTest {
    private val log = EventLog()
    private val h = MachineHarness(LengthPrefixedMachine(LIMIT, IDLE.inWholeNanoseconds, LoggedEvents(log)))

    @Test
    fun acksSurviveAFullOutlet() {
        h.room(0)
        h.feed(frames(1, 2))
        assertEquals("", h.writtenHex())
        h.room(4)
        assertEquals("00000001|EndOfMessage|", h.writtenHex())
        h.room(64)
        assertEquals("00000002|EndOfMessage|", h.writtenHex())
        assertEquals("message(10);message(1112);", log.transcript())
    }

    @Test
    fun anInboundByteIsProofOfLifeAndSilenceAbortsOnTheVirtualClock() {
        h.room(64)
        h.advance(IDLE.inWholeNanoseconds - 1)
        assertEquals(Next.wakeAt(com.ditchoom.sansio.Nanos(IDLE.inWholeNanoseconds)), h.lastNext)
        h.feed(frames(1).also { it.setLimit(1) }) // one header byte: the peer is alive
        h.advance(IDLE.inWholeNanoseconds - 1)
        assertEquals(false, h.isEnded)
        h.advance(1)
        assertEquals(true, h.isEnded)
        assertEquals(LengthPrefixed.IdleTimeout, assertIs<End.ByUs.Reset<*>>(log.lastEnd).code)
    }

    @Test
    fun aTruncatedBodyCountsItsBytesAndKeepsNone() {
        h.room(64)
        h.feed(frames(7).also { it.setLimit(5) })
        h.finish()
        val cut = assertIs<End.Failed.Protocol.Truncated>(log.lastEnd)
        assertEquals(LengthPrefixed.Message, cut.frame)
        assertEquals(9L, cut.expectedBytes)
        assertEquals(5L, cut.receivedBytes)
        h.assertNothingKept()
    }

    @Test
    fun anOversizedFrameIsRefusedAndLaterBytesAreDiscarded() {
        h.room(64)
        h.feed(frames(LIMIT + 1))
        assertEquals(true, h.isEnded)
        assertEquals(LengthPrefixed.TooLarge, assertIs<End.ByUs.Reset<*>>(log.lastEnd).code)
        assertEquals((LIMIT + 1).toLong(), h.discardedBytes)
    }
}
