package com.ditchoom.sansio.testkit

import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LimitExceeded
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.asEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** An application's own close codes: exhaustive, with the leaf every mapping needs for codes it does not know. */
sealed class AppCode(
    override val wire: Long,
    override val name: String,
) : WireCode {
    object Normal : AppCode(1000, "NORMAL")

    object TokenExpired : AppCode(4001, "TOKEN_EXPIRED")

    object Banned : AppCode(4003, "BANNED")

    class Unknown(
        wire: Long,
    ) : AppCode(wire, "UNKNOWN")

    companion object : CodeDecoder {
        /** The mapping a transport is given (wire code to [AppCode]); known codes are singletons, no allocation. */
        override fun decode(wire: Long): AppCode =
            when (wire) {
                1000L -> Normal
                4001L -> TokenExpired
                4003L -> Banned
                else -> Unknown(wire)
            }
    }
}

/**
 * Compile tests from another module than sans-io or outcome: each `when` below is an expression with no `else`, so this
 * file compiles only while what it names is exhaustive across modules: the failure kinds, every level of [End],
 * and an application's own sealed codes inside an end and in a [ReconnectDecide]. That nothing here can implement
 * `End` itself is proven by `SealedAcrossModulesTest` (jvmTest), which must see the compiler refuse it.
 */
class EndFamilyShapeTest {
    /** A protocol's own failure leaf, declared outside outcome. */
    @OptIn(ProtocolAuthor::class)
    private class QueueFull : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    private fun next(failure: Failure): String =
        when (failure.kind) {
            is FailureKind.Offline, is FailureKind.NoConnection, is FailureKind.TooSlow, is FailureKind.Busy -> "later"
            is FailureKind.NotSecure, is FailureKind.NeedsUser -> "when something changed"
            is FailureKind.Declined, is FailureKind.PeerBroken, is FailureKind.WrongCall, is FailureKind.Stopped,
            is FailureKind.Unexpected,
            -> "never"
        }

    private fun who(end: End): String =
        when (end) {
            is End.ByPeer -> "peer"
            is End.ByUs -> "us"
            is End.Broke -> "broke"
        }

    private fun code(c: EndCode): String =
        when (c) {
            EndCode.None -> "no code"
            is AppCode ->
                when (c) {
                    AppCode.Normal -> "normal"
                    AppCode.TokenExpired -> "token expired"
                    AppCode.Banned -> "banned"
                    is AppCode.Unknown -> "code ${c.wire}"
                }
            is WireCode -> "another protocol's ${c.name}"
        }

    /** What a receive loop does when its stream ends: every leaf, and the app's own codes, with no `else`. */
    private fun leaf(end: End): String =
        when (end) {
            End.PeerFinished -> "peer finished"
            is End.PeerClosed -> "peer closed, ${code(end.code)}"
            is End.PeerReset -> "peer reset, ${code(end.code)}"
            End.WeFinished -> "we finished"
            is End.WeClosed -> "we closed, ${code(end.code)}"
            is End.WeReset -> "we reset, ${code(end.code)}"
            is End.Lost -> "lost ${end.why}"
            is End.Violated -> "violation, ${code(end.code)}"
            is End.Truncated -> "truncated ${end.receivedBytes}/${end.expectedBytes}"
            is End.Overrun -> "overrun ${end.bound}"
            is End.Threw -> "threw ${end.cause}"
        }

    /** An application's reconnect policy: refresh and redial on an expired token, stop when banned, back off otherwise. */
    private val policy =
        ReconnectDecide { end, attempt, now ->
            val backoff = Nanos(now.raw + attempt * 1_000_000_000L)
            when (end) {
                is End.PeerClosed ->
                    when (end.code) {
                        AppCode.Normal, AppCode.Banned -> ReconnectDecision.GiveUp
                        AppCode.TokenExpired -> ReconnectDecision.retryAt(now)
                        else -> ReconnectDecision.retryAt(backoff)
                    }
                is End.ByPeer, is End.Lost, is End.Overrun -> ReconnectDecision.retryAt(backoff)
                is End.ByUs, is End.Broke -> ReconnectDecision.GiveUp
                else -> if (end.kind.retry === Retry.NotAsIs) ReconnectDecision.GiveUp else ReconnectDecision.retryAt(backoff)
            }
        }

    @Test
    fun failuresBranchOnTheirKind() {
        assertEquals("later", next(QueueFull()))
        assertEquals("later", next(End.Lost(LossKind.Other)))
        assertEquals("never", next(LimitExceeded(Limit.MessageBytes, 2, 1)))
    }

    @Test
    fun anEndIsReadAtAnyDepthInTheApplicationsOwnCodes() {
        val expired = End.PeerClosed(AppCode.decode(4001), PeerReason.of("token expired at 12:00"))
        assertEquals("peer", who(expired))
        assertEquals("peer closed, token expired", leaf(expired))
        assertEquals("peer reset, code 4999", leaf(End.PeerReset(AppCode.decode(4999))))
        assertEquals("peer reset, no code", leaf(End.PeerReset(EndCode.None)))
        assertEquals("us", who(End.WeFinished))
        assertEquals("we reset, banned", leaf(End.WeReset(AppCode.Banned)))
        val cut = End.Truncated(FrameKind(2), 9, 5)
        assertEquals("broke", who(cut))
        assertEquals("truncated 5/9", leaf(cut))
        assertEquals("overrun 64", leaf(End.Overrun(Limit.HeldBytes, 64)))
    }

    @Test
    fun aStreamOverALinkEndsAsItsLinkDidAndLostWhenNoneWasMade() {
        assertSame(End.PeerFinished, End.PeerFinished.asEnd())
        assertEquals("lost Other", leaf(QueueFull().asEnd()))
    }

    @Test
    fun aPolicyBranchesOnTheApplicationsCodes() {
        val now = Nanos(10)
        val reason = PeerReason.None
        assertEquals(ReconnectDecision.retryAt(now), policy.decide(End.PeerClosed(AppCode.TokenExpired, reason), 1, now))
        assertEquals(ReconnectDecision.GiveUp, policy.decide(End.PeerClosed(AppCode.Banned, reason), 1, now))
        assertEquals(ReconnectDecision.retryAt(Nanos(2_000_000_010)), policy.decide(End.Lost(LossKind.Other), 2, now))
        assertEquals(ReconnectDecision.GiveUp, policy.decide(End.WeFinished, 1, now))
    }

    private fun stopped(code: EndCode): EndCode = Want.stop(code).fold({ error("more") }, { error("bytes") }, { error("hold") }, { it })

    private fun aborted(code: EndCode): EndCode = Next.abort(code).fold({ error("idle") }, { error("wake") }, { error("reoffer") }, { it })

    @Test
    fun anAnswersCodeComesBackAsItsNumberAndNoCodeAsNoCode() {
        for (read in listOf(::stopped, ::aborted)) {
            assertSame(EndCode.None, read(EndCode.None))
            for (wire in longArrayOf(0, 1, RawCode.MAX)) assertEquals(RawCode(wire), read(RawCode(wire)))
            assertEquals(RawCode(4001), read(AppCode.TokenExpired), "the number is what travels")
            assertFailsWith<CodeOutOfRange> { read(AppCode.Unknown(-1)) }
            assertFailsWith<CodeOutOfRange> { read(AppCode.Unknown(RawCode.MAX + 1)) }
        }
        assertEquals("reoffer", Next.Reoffer.fold({ "idle" }, { "wake" }, { "reoffer" }, { "abort" }))
    }
}
