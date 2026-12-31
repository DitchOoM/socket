package com.ditchoom.http

import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.TooLarge
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.transport.ScopeEnded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What each HTTP reason names, and that each is read in one exhaustive `when` without an `else`: a case somebody adds to a closed type is a
 * compile error here until it is read. The groups ([RequestNotSent.BadCall], [ResponseLost.NoAnswer], [ResponseLost.TurnedAway],
 * [ResponseLost.NotUnderstood]) grow in a later version, so each is read as a group.
 */
class HttpReasonsTest {
    private val ended = ScopeEnded(ScopeEnd.ShutdownCalled)

    /** Every case of the closed type, once; its name is how the exhaustive `when` below answers it. */
    private fun requestNotSentName(why: RequestNotSent): String =
        when (why) {
            is RequestNotSent.NoConnection -> "NoConnection"
            is RequestNotSent.BadCall -> "BadCall"
            is RequestNotSent.AllBusy -> "AllBusy"
            RequestNotSent.ClientClosed -> "ClientClosed"
            is RequestNotSent.Intercepted -> "Intercepted"
            is NotProcessed -> "NotProcessed"
            is NeitherConnected -> "NeitherConnected"
        }

    private fun responseLostName(why: ResponseLost): String =
        when (why) {
            is ResponseLost.NoAnswer -> "NoAnswer"
            is ResponseLost.TurnedAway -> "TurnedAway"
            is ResponseLost.ConnectionEnded -> "ConnectionEnded"
            is ResponseLost.NextNotSent -> "NextNotSent"
            is ResponseLost.NotUnderstood -> "NotUnderstood"
            is ResponseLost.Intercepted -> "Intercepted"
        }

    private fun trailersName(why: TrailersNotSent): String =
        when (why) {
            is TrailersNotSent.Ended -> "Ended"
            is TrailersNotSent.WaitPassed -> "WaitPassed"
            is FieldNotAllowed -> "FieldNotAllowed"
            is Unsupported -> "Unsupported"
        }

    private fun interimName(why: InterimNotSent): String =
        when (why) {
            is InterimNotSent.Ended -> "Ended"
            is StatusNotAllowedHere -> "StatusNotAllowedHere"
            is FieldNotAllowed -> "FieldNotAllowed"
        }

    private fun callName(why: CallFailed): String =
        when (why) {
            is RequestNotSent -> "RequestNotSent"
            is ResponseLost -> "ResponseLost"
        }

    private fun requestNotSentCases(): List<Pair<String, RequestNotSent>> =
        listOf(
            "NoConnection" to RequestNotSent.NoConnection(ended),
            "BadCall" to RequestNotSent.BadCall.ContentLength(LengthMismatch(3, 4)),
            "BadCall" to RequestNotSent.BadCall.ContentNotEncoded(NotEncoded(IllegalStateException("encoder"))),
            "BadCall" to NoCodecFor("Thing"),
            "BadCall" to Unsupported(HttpVersion.Http11),
            "BadCall" to UnreadableContentLength,
            "BadCall" to ExtendedConnectNotEnabled,
            "BadCall" to VersionNotSpoken(HttpVersion.Http11),
            "BadCall" to TlsNotPossible(TlsDemand.ClientCertificate),
            "BadCall" to HeadTooLarge(Limit.MessageBytes, 10, 5),
            "AllBusy" to RequestNotSent.AllBusy(BusyKind(1)),
            "ClientClosed" to RequestNotSent.ClientClosed,
            "Intercepted" to RequestNotSent.Intercepted(IllegalStateException().let { End.Threw(it) }),
            "NotProcessed" to NotProcessed(EndCode.None),
            "NeitherConnected" to NeitherConnected(NotProcessed(EndCode.None), RequestNotSent.ClientClosed),
        )

    @Test
    fun everyCaseOfARequestThatWasNotSentIsReadByItsOwnName() {
        for ((name, why) in requestNotSentCases()) {
            assertEquals(name, requestNotSentName(why), "$why")
            assertEquals("RequestNotSent", callName(why))
        }
    }

    @Test
    fun everyCaseOfAResponseThatWasLostIsReadByItsOwnName() {
        val cases =
            listOf(
                "NoAnswer" to ResponseLost.NoAnswer.WaitPassed(DeadlinePassed(0)),
                "NoAnswer" to Silent(SilentWait.Head, 5.seconds),
                "ConnectionEnded" to ResponseLost.ConnectionEnded(End.PeerFinished),
                "NotUnderstood" to UnreadableContentLength,
                "NotUnderstood" to TooManyInterimHeads(3),
                "NotUnderstood" to StatusNotAllowedHere(Status(101)),
                "NotUnderstood" to HeadTooLarge(Limit.MessageBytes, 10, 5),
                "Intercepted" to ResponseLost.Intercepted(End.Threw(IllegalStateException())),
            )
        for ((name, why) in cases) {
            assertEquals(name, responseLostName(why), "$why")
            assertIs<CallFailed>(why) // a few belong to both families: they are read by the group asked
        }
        // The two groups that hold a status the server answered are read as their own.
        assertEquals("TurnedAway", responseLostName(assertIs(AnsweredNo(Status(404), com.ditchoom.outcome.Evidence.None))))
        assertEquals(
            "TurnedAway",
            responseLostName(assertIs(AnsweredLater(Status(503), RetryHint.Unstated, com.ditchoom.outcome.Evidence.None))),
        )
    }

    @Test
    fun everyCaseOfTrailersAndInterimHeadsThatWereNotSentIsReadByItsOwnName() {
        assertEquals("Ended", trailersName(TrailersNotSent.Ended(End.WeClosed(EndCode.None))))
        assertEquals("WaitPassed", trailersName(TrailersNotSent.WaitPassed(DeadlinePassed(0))))
        assertEquals("Unsupported", trailersName(Unsupported(HttpVersion.Http11)))
        assertEquals("Ended", interimName(InterimNotSent.Ended(End.PeerReset(EndCode.None))))
        assertEquals("StatusNotAllowedHere", interimName(StatusNotAllowedHere(Status(200))))
    }

    @Test
    fun aRequestIsNotSentForTheReasonItsLowerLayerSays() {
        assertSame(RequestNotSent.ClientClosed, requestNotSent(End.WeClosed(EndCode.None)))
        assertEquals("NotProcessed", requestNotSentName(requestNotSent(End.PeerReset(EndCode.None))))
        assertEquals(
            "NotProcessed",
            requestNotSentName(requestNotSent(End.Lost(LossKind.Other))),
            "an end before the head went reached nobody",
        )
        assertEquals("NoConnection", requestNotSentName(requestNotSent(ended)))
        assertEquals(ended, assertIs<RequestNotSent.NoConnection>(requestNotSent(ended)).why, "a scope that ended names itself")
        assertEquals(BusyKind(1), assertIs<RequestNotSent.AllBusy>(requestNotSent(com.ditchoom.outcome.Busy(BusyKind(1)))).what)
        assertEquals("BadCall", requestNotSentName(requestNotSent(LengthMismatch(1, 2))))
        assertEquals("BadCall", requestNotSentName(requestNotSent(NotEncoded(IllegalStateException()))))
        assertEquals("BadCall", requestNotSentName(requestNotSent(TooLarge(9, 8))))
        @OptIn(ProtocolAuthor::class)
        val nobody =
            object : Failure {
                override val kind: FailureKind get() = FailureKind.unexpected
            }
        assertSame(nobody, assertIs<RequestNotSent.Intercepted>(requestNotSent(nobody)).why, "an interceptor's own failure is kept whole")
        val same = NotProcessed(EndCode.None)
        assertSame(same, requestNotSent(same))
    }

    @Test
    fun aResponseIsLostForTheReasonItsLowerLayerSays() {
        assertIs<ResponseLost.NoAnswer.WaitPassed>(responseLost(DeadlinePassed(0)))
        assertEquals(End.PeerFinished, assertIs<ResponseLost.ConnectionEnded>(responseLost(End.PeerFinished)).end)
        assertEquals("TurnedAway", responseLostName(responseLost(AnsweredNo(Status(404), com.ditchoom.outcome.Evidence.None))))
        // The next request of a call whose first may have been acted on did not go: a loss that says why, and never a request that is safe to repeat.
        val hop = NotProcessed(EndCode.None)
        assertSame(hop, assertIs<ResponseLost.NextNotSent>(responseLost(hop)).why)
        // A call is a loss once its request left, and is not once it did not.
        assertIs<RequestNotSent>(callFailed(End.WeClosed(EndCode.None), sent = false))
        assertIs<ResponseLost>(callFailed(End.WeClosed(EndCode.None), sent = true))
        assertIs<ResponseLost>(callFailed(hop, sent = true))
        assertSame(hop, callFailed(hop, sent = false))
        assertTrue(answerFailed(hop) === hop, "what an answer already names is kept: REFUSED_STREAM stays a request nobody acted on")
        assertIs<ResponseLost>(answerFailed(End.PeerFinished))
    }

    @Test
    fun trailersAndInterimHeadsAreNotSentForTheEndThatCameOrTheWaitThatPassed() {
        assertEquals(End.PeerFinished, assertIs<TrailersNotSent.Ended>(trailersNotSent(End.PeerFinished)).end)
        assertIs<TrailersNotSent.WaitPassed>(trailersNotSent(DeadlinePassed(0)))
        assertEquals(End.WeFinished, assertIs<InterimNotSent.Ended>(interimNotSent(End.WeFinished)).end)
        val field = FieldNotAllowed(FieldName("connection"))
        assertSame(field, trailersNotSent(field))
        assertSame(field, interimNotSent(field))
    }
}
