package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.FrameKind
import com.ditchoom.sansio.Gone
import com.ditchoom.sansio.KindHasItsOwnLeaf
import com.ditchoom.sansio.Limit
import com.ditchoom.sansio.LimitExceeded
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.NeverThis
import com.ditchoom.sansio.NotNow
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An application's own close codes: exhaustive, with the leaf every mapping needs for codes it does not know. */
sealed interface AppCode {
    object Normal : AppCode

    object TokenExpired : AppCode

    object Banned : AppCode

    class Unrecognized(
        val raw: Int,
    ) : AppCode

    companion object {
        /** The mapping a protocol module is given (wire code to [AppCode]); known codes are singletons, no allocation. */
        fun of(raw: Int): AppCode =
            when (raw) {
                1000 -> Normal
                4001 -> TokenExpired
                4003 -> Banned
                else -> Unrecognized(raw)
            }
    }
}

/**
 * Compile tests from another module than sans-io: each `when` below is an expression with no `else`, so this file
 * compiles only while what it names is exhaustive across modules: the three failure groups, every level of [End], and
 * an application's own sealed codes inside an end, in a receive loop and in a [ReconnectDecide]. That nothing here can
 * implement `Failure` or `End` itself is proven by `SealedAcrossModulesTest` (jvmTest), which must see the compiler
 * refuse it.
 */
class EndFamilyShapeTest {
    /** A protocol's own failure leaf, declared outside sans-io. */
    private class QueueFull : NotNow {
        override val kind: FailureKind get() = FailureKind.Busy
    }

    private class SessionOver(
        override val end: End<*>,
    ) : Gone {
        override val kind: FailureKind get() = FailureKind.Ended
    }

    private fun next(failure: Failure): String =
        when (failure) {
            is NotNow -> "later"
            is Gone -> "new object"
            is NeverThis -> "never"
        }

    private fun who(end: End<*>): String =
        when (end) {
            is End.ByPeer -> "peer"
            is End.ByUs -> "us"
            is End.Failed -> "failed"
        }

    private fun where(end: End.Failed<*>): String =
        when (end) {
            is End.Failed.Link -> "link"
            is End.Failed.Protocol -> "protocol"
            is End.Failed.Bound -> "bound"
        }

    private fun code(c: AppCode): String =
        when (c) {
            AppCode.Normal -> "normal"
            AppCode.TokenExpired -> "token expired"
            AppCode.Banned -> "banned"
            is AppCode.Unrecognized -> "code ${c.raw}"
        }

    /** What a receive loop does when its stream ends: every leaf, and the app's own codes, with no `else`. */
    private fun leaf(end: End<AppCode>): String =
        when (end) {
            is End.ByPeer.Finished -> "peer finished, ${code(end.code)}"
            is End.ByPeer.Reset -> "peer reset, ${code(end.code)}"
            End.ByUs.Finished -> "we finished"
            is End.ByUs.Reset -> "we reset, ${code(end.code)}"
            is End.Failed.Link.Unreachable -> "unreachable"
            is End.Failed.Link.Lost -> "lost"
            is End.Failed.Link.Refused -> "refused"
            is End.Failed.Link.Other -> "link ${end.kind}"
            is End.Failed.Protocol.Truncated -> "truncated ${end.receivedBytes}/${end.expectedBytes}"
            is End.Failed.Protocol.Violation -> "violation, ${code(end.code)}"
            is End.Failed.Protocol.Other -> "protocol ${end.kind}"
            is End.Failed.Bound.Overrun -> "overrun ${end.bound}"
            is End.Failed.Bound.Deadline -> "deadline ${end.which.id}"
            is End.Failed.Bound.Other -> "bound ${end.kind}"
        }

    /** An application's reconnect policy: refresh and redial on an expired token, stop when banned, back off otherwise. */
    private val policy =
        ReconnectDecide<AppCode> { end, attempt, now ->
            val backoff = Nanos(now.raw + attempt * 1_000_000_000L)
            when (end) {
                is End.ByPeer.Finished ->
                    when (end.code) {
                        AppCode.Normal -> ReconnectDecision.GiveUp
                        AppCode.TokenExpired -> ReconnectDecision.retryAt(now)
                        AppCode.Banned -> ReconnectDecision.GiveUp
                        is AppCode.Unrecognized -> ReconnectDecision.retryAt(backoff)
                    }
                is End.ByPeer.Reset, is End.Failed.Link, is End.Failed.Bound -> ReconnectDecision.retryAt(backoff)
                is End.ByUs, is End.Failed.Protocol -> ReconnectDecision.GiveUp
            }
        }

    @Test
    fun failuresBranchOnTheirGroup() {
        val lost = End.Failed.Link.Lost(EndDetail.None)
        assertEquals("later", next(QueueFull()))
        assertEquals("new object", next(SessionOver(lost)))
        assertEquals("never", next(LimitExceeded(Limit.MessageBytes, 2, 1)))
        assertEquals(FailureKind.LimitExceeded, LimitExceeded(Limit.MessageBytes, 2, 1).kind)
    }

    @Test
    fun anEndIsReadAtAnyDepthInTheApplicationsOwnCodes() {
        val expired = End.ByPeer.Finished(AppCode.of(4001), PeerReason.Text("token expired at 12:00".toReadBuffer()), Fields.Empty)
        assertEquals("peer", who(expired))
        assertEquals("peer finished, token expired", leaf(expired))
        assertEquals("peer reset, code 4999", leaf(End.ByPeer.Reset(AppCode.of(4999), PeerReason.None)))
        assertEquals("us", who(End.ByUs.Finished))
        assertEquals("we reset, banned", leaf(End.ByUs.Reset(AppCode.Banned)))
        val cut = End.Failed.Protocol.Truncated(FrameKind(2), 9, 5)
        assertEquals("failed", who(cut))
        assertEquals("protocol", where(cut))
        assertEquals("truncated 5/9", leaf(cut))
        assertEquals(FailureKind.Truncated, cut.kind)
        assertEquals("bound", where(End.Failed.Bound.Overrun(Limit.HeldBytes, 64)))
        assertEquals("link Busy", leaf(End.Failed.Link.Other(FailureKind.Busy, EndDetail.None)))
    }

    @Test
    fun theReasonTextIsForLogsAndDecodedOnAccess() {
        val reason = PeerReason.Text("going away".toReadBuffer())
        assertEquals("going away", reason.text())
        assertEquals("going away", reason.text(), "text() leaves the bytes to read again")
        assertEquals(PeerReason.None, End.ByPeer.Reset(AppCode.Banned, PeerReason.None).reason)
    }

    @Test
    fun aPolicyBranchesOnTheApplicationsCodes() {
        val now = Nanos(10)
        val reason = PeerReason.None
        assertEquals(ReconnectDecision.retryAt(now), policy.decide(End.ByPeer.Finished(AppCode.TokenExpired, reason, Fields.Empty), 1, now))
        assertEquals(ReconnectDecision.GiveUp, policy.decide(End.ByPeer.Finished(AppCode.Banned, reason, Fields.Empty), 1, now))
        assertEquals(ReconnectDecision.retryAt(Nanos(2_000_000_010)), policy.decide(End.Failed.Link.Lost(EndDetail.None), 2, now))
        assertEquals(ReconnectDecision.GiveUp, policy.decide(End.ByUs.Finished, 1, now))
    }

    @Test
    fun anOtherLeafRefusesAKindThatHasItsOwnLeaf() {
        val e = assertFailsWith<KindHasItsOwnLeaf> { End.Failed.Link.Other(FailureKind.Lost, EndDetail.None) }
        assertEquals(FailureKind.Lost, e.kind)
        assertFailsWith<KindHasItsOwnLeaf> { End.Failed.Protocol.Other(FailureKind.Truncated, EndDetail.None) }
        assertFailsWith<KindHasItsOwnLeaf> { End.Failed.Bound.Other(FailureKind.Deadline, EndDetail.None) }
    }
}
