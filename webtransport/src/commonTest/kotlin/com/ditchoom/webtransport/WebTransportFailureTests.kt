package com.ditchoom.webtransport

import com.ditchoom.buffer.bytes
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
            WebTransportFailure.PeerDoesNotSupport -> "peer-no-support"
            is WebTransportFailure.ConnectRejected -> "connect-rejected"
            is WebTransportFailure.PeerSessionLimit -> "peer-session-limit"
            WebTransportFailure.DatagramsNotEnabled -> "datagrams-not-enabled"
            is WebTransportFailure.StreamAborted -> "stream-aborted"
            WebTransportFailure.StreamAbortedWithoutCode -> "stream-aborted-without-code"
            is WebTransportFailure.TlsBadCertificate -> "tls-bad-certificate"
            is WebTransportFailure.TlsHandshakeFailed -> "tls-handshake-failed"
            is WebTransportFailure.SessionLimitReached -> "session-limit-reached"
            WebTransportFailure.ConnectionGoingAway -> "connection-going-away"
            WebTransportFailure.SettingsDeadlinePassed -> "settings-deadline-passed"
            is WebTransportFailure.SubprotocolUnencodable -> "subprotocol-unencodable"
            is WebTransportFailure.SubprotocolMismatch -> "subprotocol-mismatch"
            is WebTransportFailure.ConnectStreamReset -> "connect-stream-reset"
            is WebTransportFailure.MalformedConnectResponse -> "malformed-connect-response"
            WebTransportFailure.ConnectDeadlinePassed -> "connect-deadline-passed"
            is WebTransportFailure.ConnectionEnded -> "connection-ended"
            is WebTransportFailure.SessionEnded -> "session-ended"
            WebTransportFailure.SessionNotEstablished -> "session-not-established"
            is WebTransportFailure.PayloadTooLarge -> "payload-too-large"
            WebTransportFailure.DatagramReceiverBusy -> "datagram-receiver-busy"
            is WebTransportFailure.CloseReasonTooLong -> "close-reason-too-long"
            WebTransportFailure.StreamOpenDeadlinePassed -> "stream-open-deadline-passed"
            is WebTransportFailure.StreamBroken -> "stream-broken"
            WebTransportFailure.StreamSendFinished -> "stream-send-finished"
            WebTransportFailure.WriteDeadlinePassed -> "write-deadline-passed"
            WebTransportFailure.WriterBusy -> "writer-busy"
            is WebTransportFailure.PlatformFailed -> "platform-failed"
        }

    private val allVariants: List<WebTransportFailure> =
        listOf(
            WebTransportFailure.NotEnabledLocally,
            WebTransportFailure.PeerDoesNotSupport,
            WebTransportFailure.ConnectRejected(status = 401),
            WebTransportFailure.PeerSessionLimit(attempts = 4),
            WebTransportFailure.DatagramsNotEnabled,
            WebTransportFailure.StreamAborted(errorCode = 7u),
            WebTransportFailure.StreamAbortedWithoutCode,
            WebTransportFailure.TlsBadCertificate(PlatformDetail.Text("untrusted")),
            WebTransportFailure.TlsHandshakeFailed(PlatformDetail.Text("alert")),
            WebTransportFailure.SessionLimitReached(2u),
            WebTransportFailure.ConnectionGoingAway,
            WebTransportFailure.SettingsDeadlinePassed,
            WebTransportFailure.SubprotocolUnencodable("a"),
            WebTransportFailure.SubprotocolMismatch("b"),
            WebTransportFailure.ConnectStreamReset(7L),
            WebTransportFailure.MalformedConnectResponse(PlatformDetail.None),
            WebTransportFailure.ConnectDeadlinePassed,
            WebTransportFailure.ConnectionEnded(PlatformDetail.None),
            WebTransportFailure.SessionEnded(PlatformDetail.None),
            WebTransportFailure.SessionNotEstablished,
            WebTransportFailure.PayloadTooLarge(2.bytes, 1.bytes),
            WebTransportFailure.DatagramReceiverBusy,
            WebTransportFailure.CloseReasonTooLong(2000.bytes),
            WebTransportFailure.StreamOpenDeadlinePassed,
            WebTransportFailure.StreamBroken(PlatformDetail.None),
            WebTransportFailure.StreamSendFinished,
            WebTransportFailure.WriteDeadlinePassed,
            WebTransportFailure.WriterBusy,
            WebTransportFailure.PlatformFailed(PlatformDetail.Text("dropped")),
        )

    @Test
    fun everyVariant_hasADistinctTag_coveredExhaustively() {
        val tags = allVariants.map { it.tag() }
        assertEquals(tags.size, tags.toSet().size, "each variant must map to a distinct tag")
    }

    @Test
    fun describe_isStableAndRenderedFromTypedFields() {
        assertEquals("WebTransport session was rejected with status 401", WebTransportFailure.ConnectRejected(401).describe())
        assertEquals("WebTransport stream aborted by peer (code 7)", WebTransportFailure.StreamAborted(7u).describe())
        assertEquals(
            "WebTransport stream aborted by peer (code not reported by the platform)",
            WebTransportFailure.StreamAbortedWithoutCode.describe(),
        )
        assertTrue(WebTransportFailure.TlsBadCertificate(PlatformDetail.Text("untrusted")).describe().contains("certificate"))
        assertTrue(WebTransportFailure.TlsHandshakeFailed(PlatformDetail.Text("alert")).describe().contains("handshake"))
    }

    @Test
    fun dataVariants_areStructurallyDeterministic() {
        assertEquals(WebTransportFailure.ConnectRejected(401), WebTransportFailure.ConnectRejected(401))
        assertNotEquals(WebTransportFailure.ConnectRejected(401), WebTransportFailure.ConnectRejected(404))
        assertEquals(WebTransportFailure.StreamAborted(7u), WebTransportFailure.StreamAborted(7u))
        // typed fields are first-class
        assertEquals(7u, WebTransportFailure.StreamAborted(7u).errorCode)
        assertEquals(PlatformDetail.Text("x"), WebTransportFailure.TlsBadCertificate(PlatformDetail.Text("x")).detail)
    }

    @Test
    fun bothStreamAbortExceptions_areCaughtAsOneType_andCarryTheirFailure() {
        val aborts: List<WebTransportStreamAbortException> =
            listOf(WebTransportStreamException(7u), WebTransportStreamAbortedWithoutCodeException())
        assertEquals(
            listOf(WebTransportFailure.StreamAborted(7u), WebTransportFailure.StreamAbortedWithoutCode),
            aborts.map { it.failure },
        )
    }
}
