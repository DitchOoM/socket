package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals

/** Keeps each whole message with [credit], and takes the credit back in every flush. */
private class CreditKeeper(
    private val credit: Credit,
) : Machine {
    val kept = mutableListOf<ByteSegments>()
    var taken = 0L

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        if (mark == Mark.EndOfMessage && input.bytes.hasRemaining()) kept += input.keep(input.bytes.remaining(), credit)
        return if (mark == Mark.EndOfMessage) Want.More else Want.atLeast((input.bytes.remaining() + 1).bytes)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        taken += credit.take().inWholeBytes
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

class WsCreditTest {
    /**
     * A fragmented message is the carrier's own bytes (joined, unmasked), not the link's. A machine that keeps it with a
     * credit gets the credit back on the link's wake when it releases it; it used to throw CreditNotOffered.
     */
    @Test
    fun aMessageTheCarrierJoinedCanBeKeptWithACreditThatComesBackOnRelease() {
        val credit = Credit()
        val keeper = CreditKeeper(credit)
        lateinit var h: MachineHarness
        val carrier =
            WsCarrier(
                keeper,
                WsRequest("example.com", "/"),
                WsCloseCode.Decoder,
                Limits.Default.maxMessageBytes.inWholeBytes,
                1L shl 24,
                BufferFactory.managed(),
                SeededRandomSource(5),
                LaneWake { h.wake.wake() },
            )
        h = MachineHarness(carrier, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        h.feed(switching(h.written(), ""))
        h.room(1 shl 20)
        h.feed(serverFrame(2, ByteArray(3000) { 1 }, fin = false).buffer())
        h.feed(serverFrame(0, ByteArray(7000) { 2 }).buffer())
        val message = keeper.kept.single()
        assertEquals(10_000L, message.size.inWholeBytes)
        assertEquals(0L, keeper.taken)
        message.close()
        assertEquals(10_000L, keeper.taken, "the release woke the lane and its flush took the credit")
    }
}
