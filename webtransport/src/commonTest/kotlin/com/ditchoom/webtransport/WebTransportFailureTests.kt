package com.ditchoom.webtransport

import com.ditchoom.http.Status
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.transport.PlatformDetail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Pure, deterministic tests for the neutral [WebTransportFailure] model — no I/O, so they run on every
 * platform. Same guarantees as the http3-side twin: (1) [WebTransportFailure.describe] renders a stable
 * message from typed fields, (2) data-class variants are structurally comparable (deterministic
 * equality), (3) the `else`-free `when` in [tag] is the compile-time exhaustiveness guard.
 */
class WebTransportFailureTests {
    // Else-free classifier: a new WebTransportFailure variant breaks compilation here until handled.
    private fun WebTransportFailure.tag(): String =
        when (this) {
            WebTransportFailure.NotEnabledLocally -> "not-enabled-locally"
            WebTransportFailure.DialCheckNotPossible -> "dial-check-not-possible"
            WebTransportFailure.PinsAfterTheHandshake -> "pins-after-the-handshake"
            is WebTransportFailure.PeerDoesNotSupport -> "peer-no-support"
            is WebTransportFailure.ConnectRejected -> "connect-rejected"
            is WebTransportFailure.PeerSessionLimit -> "peer-session-limit"
            is WebTransportFailure.SessionLimitReached -> "session-limit-reached"
            WebTransportFailure.ConnectionGoingAway -> "connection-going-away"
            WebTransportFailure.SettingsDeadlinePassed -> "settings-deadline-passed"
            is WebTransportFailure.ProtocolUnencodable -> "protocol-unencodable"
            is WebTransportFailure.ProtocolMismatch -> "protocol-mismatch"
            is WebTransportFailure.ConnectStreamReset -> "connect-stream-reset"
            is WebTransportFailure.MalformedConnectResponse -> "malformed-connect-response"
            WebTransportFailure.ConnectDeadlinePassed -> "connect-deadline-passed"
            is WebTransportFailure.ConnectionEnded -> "connection-ended"
            is WebTransportFailure.PlatformFailed -> "platform-failed"
            is WebTransportFailure.Offer -> tag()
        }

    private fun WebTransportFailure.Offer.tag(): String =
        when (this) {
            WebTransportFailure.Offer.AlreadyAnswered -> "offer-already-answered"
            is WebTransportFailure.Offer.ProtocolNotOffered -> "offer-protocol-not-offered"
            is WebTransportFailure.Offer.AnswerNotSendable -> "offer-answer-not-sendable"
            is WebTransportFailure.Offer.NotAnErrorStatus -> "offer-not-an-error-status"
            is WebTransportFailure.Offer.ClientGone -> "offer-client-gone"
        }

    private val allVariants: List<WebTransportFailure> =
        listOf(
            WebTransportFailure.NotEnabledLocally,
            WebTransportFailure.DialCheckNotPossible,
            WebTransportFailure.PinsAfterTheHandshake,
            WebTransportFailure.PeerDoesNotSupport(PlatformDetail.Text("TransportDatagrams")),
            WebTransportFailure.ConnectRejected(Status(401)),
            WebTransportFailure.PeerSessionLimit(attempts = 4),
            WebTransportFailure.SessionLimitReached(2u),
            WebTransportFailure.ConnectionGoingAway,
            WebTransportFailure.SettingsDeadlinePassed,
            WebTransportFailure.ProtocolUnencodable("a"),
            WebTransportFailure.ProtocolMismatch("b"),
            WebTransportFailure.ConnectStreamReset(7L),
            WebTransportFailure.MalformedConnectResponse(PlatformDetail.None),
            WebTransportFailure.ConnectDeadlinePassed,
            WebTransportFailure.ConnectionEnded(End.PeerFinished),
            WebTransportFailure.PlatformFailed(PlatformDetail.Text("dropped")),
            WebTransportFailure.Offer.AlreadyAnswered,
            WebTransportFailure.Offer.ProtocolNotOffered("c"),
            WebTransportFailure.Offer.AnswerNotSendable(PlatformDetail.None),
            WebTransportFailure.Offer.NotAnErrorStatus(Status(200)),
            WebTransportFailure.Offer.ClientGone(End.Lost(LossKind.Other)),
        )

    @Test
    fun everyVariant_hasADistinctTag_coveredExhaustively() {
        val tags = allVariants.map { it.tag() }
        assertEquals(tags.size, tags.toSet().size, "each variant must map to a distinct tag")
    }

    /** What to do about a session that never was follows from how its connection ended, which an app can ask. */
    @Test
    fun aConnectionThatEndedSaysHow() {
        for (end in listOf(End.PeerFinished, End.WeClosed(RawCode(3L)), End.Lost(LossKind.NetworkGone))) {
            val failure = WebTransportFailure.ConnectionEnded(end)
            assertEquals(end.kind, failure.kind)
            assertTrue(end.toString() in failure.describe(), failure.describe())
        }
    }

    @Test
    fun describe_isStableAndRenderedFromTypedFields() {
        assertEquals("WebTransport session was rejected with status 401", WebTransportFailure.ConnectRejected(Status(401)).describe())
    }

    @Test
    fun dataVariants_areStructurallyDeterministic() {
        assertEquals(WebTransportFailure.ConnectRejected(Status(401)), WebTransportFailure.ConnectRejected(Status(401)))
        assertNotEquals(WebTransportFailure.ConnectRejected(Status(401)), WebTransportFailure.ConnectRejected(Status(404)))
        // typed fields are first-class
        assertEquals(PlatformDetail.Text("x"), WebTransportFailure.PlatformFailed(PlatformDetail.Text("x")).detail)
    }
}
