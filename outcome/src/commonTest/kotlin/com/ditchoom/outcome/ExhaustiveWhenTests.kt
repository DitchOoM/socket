package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Each sealed level is matched with no `else`: if a leaf or group is added, this file stops compiling. It also stands in
 * for another module's layered violation type (sealed per protocol, a category, the exact leaf).
 */
class ExhaustiveWhenTests {
    private sealed interface SampleViolation : End.Violated {
        override val spec: SpecRef get() = SpecRef("RFC 9114 section 7.2")
        override val at: FrameKind get() = FrameKind.None
        override val evidence: Evidence get() = Evidence.None
    }

    private sealed interface Framing : SampleViolation

    private object UnexpectedFrame : Framing {
        override val code: WireCode = Code
        override val path: String = "SampleViolation/Framing/UnexpectedFrame"

        override fun toString(): String = render()
    }

    private object Code : WireCode {
        override val wire: Long = 0x105
        override val name: String = "H3_FRAME_UNEXPECTED"
    }

    private fun group(f: Failure): String =
        when (f) {
            is Unavailable -> "unavailable"
            is Rejected -> "rejected"
            is End -> "end"
        }

    private fun who(e: End): String =
        when (e) {
            is End.ByPeer -> "peer"
            is End.ByUs -> "us"
            is End.Broke -> "broke"
        }

    private fun byPeer(e: End.ByPeer): String =
        when (e) {
            End.PeerFinished -> "finished"
            is End.PeerClosed -> "closed"
            is End.PeerReset -> "reset"
        }

    private fun byUs(e: End.ByUs): String =
        when (e) {
            End.WeFinished -> "finished"
            is End.WeClosed -> "closed"
            is End.WeReset -> "reset"
        }

    private fun broke(e: End.Broke): String =
        when (e) {
            is End.Lost -> "lost"
            is End.Violated -> "violated"
            is End.Truncated -> "truncated"
            is End.Overrun -> "overrun"
            is End.Threw -> "threw"
        }

    private fun code(c: EndCode): String =
        when (c) {
            EndCode.None -> "none"
            is WireCode -> "wire"
        }

    private fun reason(r: PeerReason): String =
        when (r) {
            PeerReason.None -> "none"
            is PeerReason.Text -> "text"
        }

    private fun violation(v: SampleViolation): String =
        when (v) {
            is Framing ->
                when (v) {
                    UnexpectedFrame -> "unexpected"
                }
        }

    @Test
    fun everyLevelIsExhaustive() {
        assertEquals("unavailable", group(Busy(BusyKind.Queue)))
        assertEquals("rejected", group(TooLarge(2, 1)))
        assertEquals("end", group(End.PeerFinished))
        assertEquals("peer", who(End.PeerFinished))
        assertEquals("us", who(End.WeFinished))
        assertEquals("broke", who(End.Lost(LossKind.Other)))
        assertEquals("reset", byPeer(End.PeerReset(EndCode.None)))
        assertEquals("closed", byUs(End.WeClosed(Code)))
        assertEquals("violated", broke(UnexpectedFrame))
        assertEquals("none", code(EndCode.None))
        assertEquals("wire", code(RawCode(1)))
        assertEquals("none", reason(PeerReason.None))
        assertEquals("unexpected", violation(UnexpectedFrame))
        assertEquals(
            "Failure/End/Broke/Violated/SampleViolation/Framing/UnexpectedFrame(code=H3_FRAME_UNEXPECTED(0x105), spec=RFC 9114 section 7.2, at=FrameKind.None, evidence=Evidence(size=0))",
            UnexpectedFrame.toString(),
        )
    }

    @Test
    fun aRawCodeOutsideTheRangeIsRefused() {
        kotlin.test.assertFailsWith<CodeOutOfRange> { RawCode(-1) }
        kotlin.test.assertFailsWith<CodeOutOfRange> { RawCode(RawCode.MAX + 1) }
    }
}
