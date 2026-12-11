package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.transport.LocalStall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * The result taxonomy, held by the compiler: each `when` below is exhaustive without `else` only while every reason sits
 * in one sealed group, and one declaration answers every operation it applies to.
 */
class ResultTaxonomyTests {
    private fun next(written: StreamWrite): String =
        when (written) {
            StreamWrite.Written -> GO
            is Gone -> STOP
            is NotNow -> WAIT
            is NeverThis -> SPLIT
        }

    private fun next(sent: StreamSend): String =
        when (sent) {
            StreamSend.Sent -> GO
            is Gone -> STOP
            is NotNow -> WAIT
            is NeverThis -> SPLIT
        }

    private fun next(sent: DatagramSend): String =
        when (sent) {
            DatagramSend.Sent -> GO
            is Gone -> STOP
            is NotNow -> WAIT
            is NeverThis -> SPLIT
        }

    private fun next(room: StreamRoom): String =
        when (room) {
            StreamRoom.Room -> GO
            StreamRoom.DeadlinePassed -> WAIT
            is Gone.Over -> STOP
        }

    private fun who(end: QuicConnectionEnd): String =
        when (end) {
            is QuicConnectionEnd.ByASide -> "side"
            is QuicConnectionEnd.TimedOut -> "time"
            is QuicConnectionEnd.Network -> "network"
            is QuicConnectionEnd.Refused -> "refused"
            is QuicConnectionEnd.OurFailure -> "ours"
            is QuicConnectionEnd.Lifecycle -> "lifecycle"
        }

    private fun subject(refusal: QuicRefusal): String =
        when (refusal) {
            is QuicRefusal.Option -> "option"
            is QuicRefusal.Platform -> "platform"
            is QuicRefusal.InUse -> "in use"
        }

    @Test
    fun oneDeclarationAnswersEveryOperationItAppliesTo() {
        val ended = Gone.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported))
        assertEquals(STOP, next(ended as StreamWrite))
        assertEquals(STOP, next(ended as StreamSend))
        assertEquals(STOP, next(ended as DatagramSend))
        assertEquals(STOP, next(ended as StreamRoom))

        val tooLarge = NeverThis.TooLarge(neededBytes = 1201.bytes, maxBytes = 1200.bytes)
        assertEquals(SPLIT, next(tooLarge as StreamWrite))
        assertEquals(SPLIT, next(tooLarge as StreamSend))
        assertEquals(SPLIT, next(tooLarge as DatagramSend))

        assertEquals(WAIT, next(NotNow.SenderBusy as StreamWrite))
        assertEquals(WAIT, next(NotNow.SenderBusy as StreamSend))
        assertEquals(STOP, next(Gone.Finished as StreamWrite))
        assertEquals(STOP, next(Gone.Finished as StreamSend))
        assertEquals(STOP, next(Gone.NotNegotiated))
        assertEquals(STOP, next(Gone.DeadlinePassed(7)))
        assertSame<Any>(Gone.Finished, assertIs<StreamRoom>(Gone.Finished), "a singleton stays one object in every role")
    }

    @Test
    fun endsAndRefusalsAreGroupedByWhoOrWhat() {
        assertEquals("side", who(QuicConnectionEnd.ByASide.ByLocal(QuicError.NoError)))
        assertEquals("time", who(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)))
        assertEquals("network", who(QuicConnectionEnd.Network.NoErrorRecorded))
        assertEquals("ours", who(QuicConnectionEnd.OurFailure.LoopStopped))
        assertEquals("lifecycle", who(QuicConnectionEnd.Lifecycle.Released))
        assertEquals("option", subject(QuicRefusal.Option.MaxUdpPayload.TooSmall(requested = 1000.bytes, smallest = 1200.bytes)))
        assertEquals("platform", subject(QuicRefusal.Platform.NoQuic))
        assertEquals("in use", subject(QuicRefusal.InUse.Channel))
    }

    private companion object {
        const val GO = "go"
        const val STOP = "stop"
        const val WAIT = "wait"
        const val SPLIT = "split"
    }
}
