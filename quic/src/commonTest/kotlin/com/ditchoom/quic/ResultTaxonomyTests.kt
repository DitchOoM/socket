package com.ditchoom.quic

import com.ditchoom.buffer.bytes
import com.ditchoom.io.LocalStall
import com.ditchoom.transport.TlsIdentityFault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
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
            StreamSend.Queued -> GO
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
            is QuicConnectionEnd.Closed -> "closed"
            is QuicConnectionEnd.TimedOut -> "time"
            is QuicConnectionEnd.Network -> "network"
            is QuicConnectionEnd.Refused -> "refused"
            is QuicConnectionEnd.Crashed -> "crashed"
        }

    private fun subject(refusal: QuicRefusal): String =
        when (refusal) {
            is QuicRefusal.Option -> "option"
            is QuicRefusal.Platform -> "platform"
            is QuicRefusal.InUse -> "in use"
            is QuicRefusal.CaptureMemory -> "capture memory"
            is QuicRefusal.Identity -> "identity"
        }

    @Test
    fun aRefusalThatSaysWhatWasThrownIsRaisedWithItAsItsCause() {
        val thrown = IllegalStateException("no memory")
        val threw = QuicRefusal.CaptureMemory(1.bytes, QuicRefusal.CaptureMemory.Why.FactoryThrew(thrown))
        assertSame(thrown, QuicRefusedException(threw).cause)
        val notNative = QuicRefusal.CaptureMemory(1.bytes, QuicRefusal.CaptureMemory.Why.NotNative)
        for (refusal in listOf(notNative, QuicRefusal.InUse.Channel)) assertNull(QuicRefusedException(refusal).cause)
    }

    @Test
    fun oneDeclarationAnswersEveryOperationItAppliesTo() {
        val ended = Gone.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported))
        assertEquals(STOP, next(ended as StreamWrite))
        assertEquals(STOP, next(ended as StreamSend))
        assertEquals(STOP, next(ended as StreamRoom))

        val tooLarge = NeverThis.TooLarge(neededBytes = 1201.bytes, maxBytes = 1200.bytes)
        assertEquals(SPLIT, next(tooLarge as StreamWrite))
        assertEquals(SPLIT, next(tooLarge as StreamSend))

        assertEquals(WAIT, next(NotNow.SenderBusy as StreamWrite))
        assertEquals(WAIT, next(NotNow.SenderBusy as StreamSend))
        assertEquals(STOP, next(Gone.Finished as StreamWrite))
        assertEquals(STOP, next(Gone.Finished as StreamSend))
        assertEquals(STOP, next(Gone.DeadlinePassed(7)))
        assertSame<Any>(Gone.Finished, assertIs<StreamRoom>(Gone.Finished), "a singleton stays one object in every role")
    }

    @Test
    fun endsAndRefusalsAreGroupedByWhoOrWhat() {
        assertEquals("closed", who(QuicConnectionEnd.Closed.ByUs.App(QuicError.NoError)))
        assertEquals("time", who(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)))
        assertEquals("network", who(QuicConnectionEnd.Network.Unexplained))
        assertEquals("closed", who(QuicConnectionEnd.Closed.ByUs.LoopStopped))
        assertEquals("crashed", who(QuicConnectionEnd.Crashed(IllegalStateException())))
        assertEquals("closed", who(QuicConnectionEnd.Closed.ByUs.Released))
        assertEquals("option", subject(QuicRefusal.Option.MaxUdpPayload.TooSmall(requested = 1000.bytes, smallest = 1200.bytes)))
        assertEquals("platform", subject(QuicRefusal.Platform.NoQuic))
        assertEquals("in use", subject(QuicRefusal.InUse.Channel))
        assertEquals("identity", subject(QuicRefusal.Identity(TlsIdentityFault.Incomplete)))
    }

    private companion object {
        const val GO = "go"
        const val STOP = "stop"
        const val WAIT = "wait"
        const val SPLIT = "split"
    }
}
