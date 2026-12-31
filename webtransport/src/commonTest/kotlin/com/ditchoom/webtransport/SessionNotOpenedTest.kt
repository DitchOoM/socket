@file:OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class, ProtocolAuthor::class)

package com.ditchoom.webtransport

import com.ditchoom.http.Status
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.UnnamedFailure
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.ScopeEnded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What each reason of [SessionNotOpened] and [OfferNotTaken] names, and that each is read in one exhaustive `when` without an `else`: a case somebody
 * adds to a closed type is a compile error here until it is read. [SessionNotOpened.CannotWebTransport], [SessionNotOpened.BadSetup] and
 * [SessionNotOpened.NotKnown] grow in a later version, so each is read as a group first and by its cases second (with the `else` that a group
 * needs outside its own file).
 */
class SessionNotOpenedTest {
    private val ended = ScopeEnded(ScopeEnd.ShutdownCalled)

    /** Every case of the closed type, once. */
    private fun SessionNotOpened.group(): String =
        when (this) {
            is SessionNotOpened.NoConnection -> "NoConnection"
            is SessionNotOpened.Refused -> "Refused"
            is SessionNotOpened.CannotWebTransport -> "CannotWebTransport"
            is SessionNotOpened.Ended -> "Ended"
            is SessionNotOpened.BadSetup -> "BadSetup"
            is SessionNotOpened.NotKnown -> "NotKnown"
        }

    private fun SessionNotOpened.CannotWebTransport.case(): String =
        when (this) {
            is SessionNotOpened.CannotWebTransport.PeerDoesNotSupport -> "PeerDoesNotSupport"
            is SessionNotOpened.CannotWebTransport.PeerSessionLimit -> "PeerSessionLimit"
            is SessionNotOpened.CannotWebTransport.SessionLimitReached -> "SessionLimitReached"
            SessionNotOpened.CannotWebTransport.ConnectionGoingAway -> "ConnectionGoingAway"
            SessionNotOpened.CannotWebTransport.SettingsDeadlinePassed -> "SettingsDeadlinePassed"
            SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed -> "ConnectDeadlinePassed"
            else -> "unnamed group"
        }

    private fun SessionNotOpened.BadSetup.case(): String =
        when (this) {
            SessionNotOpened.BadSetup.NotEnabledLocally -> "NotEnabledLocally"
            SessionNotOpened.BadSetup.DialCheckNotPossible -> "DialCheckNotPossible"
            SessionNotOpened.BadSetup.PinsAfterTheHandshake -> "PinsAfterTheHandshake"
            is SessionNotOpened.BadSetup.ProtocolUnencodable -> "ProtocolUnencodable"
            else -> "unnamed group"
        }

    private fun SessionNotOpened.NotKnown.case(): String =
        when (this) {
            is SessionNotOpened.NotKnown.ProtocolMismatch -> "ProtocolMismatch"
            is SessionNotOpened.NotKnown.MalformedConnectResponse -> "MalformedConnectResponse"
            is SessionNotOpened.NotKnown.PlatformFailed -> "PlatformFailed"
            is SessionNotOpened.NotKnown.Unnamed -> "Unnamed"
            else -> "unnamed group"
        }

    private fun OfferNotTaken.case(): String =
        when (this) {
            OfferNotTaken.AlreadyAnswered -> "AlreadyAnswered"
            is OfferNotTaken.ProtocolNotOffered -> "ProtocolNotOffered"
            is OfferNotTaken.AnswerNotSendable -> "AnswerNotSendable"
            is OfferNotTaken.NotAnErrorStatus -> "NotAnErrorStatus"
            is OfferNotTaken.ClientGone -> "ClientGone"
        }

    private fun sessionCases(): List<Pair<String, SessionNotOpened>> =
        listOf(
            "NoConnection" to SessionNotOpened.NoConnection(ended),
            "Refused" to SessionNotOpened.Refused(Status(401)),
            "CannotWebTransport" to SessionNotOpened.CannotWebTransport.PeerDoesNotSupport(PlatformDetail.Text("TransportDatagrams")),
            "CannotWebTransport" to SessionNotOpened.CannotWebTransport.PeerSessionLimit(attempts = 4),
            "CannotWebTransport" to SessionNotOpened.CannotWebTransport.SessionLimitReached(2u),
            "CannotWebTransport" to SessionNotOpened.CannotWebTransport.ConnectionGoingAway,
            "CannotWebTransport" to SessionNotOpened.CannotWebTransport.SettingsDeadlinePassed,
            "CannotWebTransport" to SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed,
            "Ended" to SessionNotOpened.Ended(End.PeerFinished),
            "BadSetup" to SessionNotOpened.BadSetup.NotEnabledLocally,
            "BadSetup" to SessionNotOpened.BadSetup.DialCheckNotPossible,
            "BadSetup" to SessionNotOpened.BadSetup.PinsAfterTheHandshake,
            "BadSetup" to SessionNotOpened.BadSetup.ProtocolUnencodable("a"),
            "NotKnown" to SessionNotOpened.NotKnown.ProtocolMismatch("b"),
            "NotKnown" to SessionNotOpened.NotKnown.MalformedConnectResponse(PlatformDetail.None),
            "NotKnown" to SessionNotOpened.NotKnown.PlatformFailed(PlatformDetail.Text("dropped")),
            "NotKnown" to SessionNotOpened.NotKnown.Unnamed(End.Lost(LossKind.Other)),
        )

    @Test
    fun everyCaseOfASessionThatWasNotOpenedIsReadByItsGroup() {
        for ((group, why) in sessionCases()) assertEquals(group, why.group(), "$why")
    }

    @Test
    fun everyCaseInsideAGroupIsReadByItsOwnNameAndNoneIsLeftToTheUnnamedGroup() {
        val names = ArrayList<String>()
        for ((_, why) in sessionCases()) {
            names +=
                when (why) {
                    is SessionNotOpened.CannotWebTransport -> why.case()
                    is SessionNotOpened.BadSetup -> why.case()
                    is SessionNotOpened.NotKnown -> why.case()
                    else -> continue
                }
        }
        assertTrue("unnamed group" !in names, "$names")
        assertEquals(names.size, names.toSet().size, "each case is read by a name of its own: $names")
    }

    @Test
    fun everyCaseOfAnOfferThatWasNotTakenIsReadByItsOwnName() {
        val cases =
            listOf(
                "AlreadyAnswered" to OfferNotTaken.AlreadyAnswered,
                "ProtocolNotOffered" to OfferNotTaken.ProtocolNotOffered("c"),
                "AnswerNotSendable" to OfferNotTaken.AnswerNotSendable(PlatformDetail.None),
                "NotAnErrorStatus" to OfferNotTaken.NotAnErrorStatus(Status(200)),
                "ClientGone" to OfferNotTaken.ClientGone(End.Lost(LossKind.Other)),
            )
        for ((name, why) in cases) assertEquals(name, why.case(), "$why")
    }

    /** An offer taken wrongly is the call's to change, and only a client that left is the network's: the kind says so before the case is read. */
    @Test
    fun anAnswerThatCannotBeSentIsAWrongCallAndAClientThatLeftTakesTheKindOfItsEnd() {
        val wrong =
            listOf(
                OfferNotTaken.AlreadyAnswered,
                OfferNotTaken.ProtocolNotOffered("c"),
                OfferNotTaken.AnswerNotSendable(PlatformDetail.None),
                OfferNotTaken.NotAnErrorStatus(Status(200)),
            )
        for (why in wrong) assertSame(FailureKind.wrongCall, why.kind, "$why")
        val gone = End.PeerReset(EndCode.None)
        assertEquals(gone.kind, OfferNotTaken.ClientGone(gone).kind)
    }

    /** What to do about a session that never was follows from how its connection ended, which an app can ask. */
    @Test
    fun aConnectionThatEndedSaysHow() {
        for (end in listOf(End.PeerFinished, End.WeClosed(RawCode(3L)), End.Lost(LossKind.NetworkGone))) {
            val failure = SessionNotOpened.Ended(end)
            assertEquals(end.kind, failure.kind)
            assertTrue(end.toString() in "$failure", "$failure")
        }
    }

    /** A dial's own reason stands one step deeper, whole, with its own kind. */
    @Test
    fun aConnectionThatWasNotMadeKeepsTheDialsReason() {
        val why = SessionNotOpened.NoConnection(ended)
        assertSame(ended, why.why)
        assertEquals(ended.kind, why.kind)
    }

    @Test
    fun aStatusIsFirstClassAndTheKindFollowsIt() {
        assertEquals(401, SessionNotOpened.Refused(Status(401)).status.code)
        assertNotEquals<Failure>(SessionNotOpened.Refused(Status(401)), SessionNotOpened.Refused(Status(404)))
        assertNotEquals(SessionNotOpened.Refused(Status(401)).kind, SessionNotOpened.Refused(Status(503)).kind)
    }

    @Test
    fun casesAreEqualByWhatTheyHold() {
        assertEquals(SessionNotOpened.Refused(Status(401)), SessionNotOpened.Refused(Status(401)))
        assertEquals(PlatformDetail.Text("x"), SessionNotOpened.NotKnown.PlatformFailed(PlatformDetail.Text("x")).detail)
        assertEquals(SessionNotOpened.CannotWebTransport.PeerSessionLimit(4), SessionNotOpened.CannotWebTransport.PeerSessionLimit(4))
        assertEquals(OfferNotTaken.ProtocolNotOffered("c"), OfferNotTaken.ProtocolNotOffered("c"))
    }

    @Test
    fun theMapNamesWhatTheLayersBelowSay() {
        val dial = ended
        assertSame(dial, assertIs<SessionNotOpened.NoConnection>(sessionNotOpened(dial)).why)
        val end = End.PeerReset(EndCode.None)
        assertSame(end, assertIs<SessionNotOpened.Ended>(sessionNotOpened(end)).end)
        val named = SessionNotOpened.Refused(Status(404))
        assertSame(named, sessionNotOpened(named))
    }

    @Test
    fun aFailureNoCaseCanNameIsStillAnsweredWithTheFailureInsideAndToldAsADefect() {
        val told = ArrayList<UnnamedFailure>()
        val before = UnnamedFailures.sink
        UnnamedFailures.sink = { told += it }
        try {
            val other =
                object : Failure {
                    override val kind: FailureKind get() = FailureKind.busy
                }
            val why = assertIs<SessionNotOpened.NotKnown.Unnamed>(sessionNotOpened(other))
            assertSame(other, why.why)
            assertSame(FailureKind.busy, why.kind)
            assertEquals(1, told.size)
            assertSame(other, told.single().failure)
        } finally {
            UnnamedFailures.sink = before
        }
    }
}
