package com.ditchoom.quic

import com.ditchoom.outcome.FactsOf
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.failureFacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class QuicErrorTests {
    // --- Transport error code mapping (RFC 9000 §20.1) ---

    @Test
    fun fromTransportCode_noError() {
        val error = QuicError.fromTransportCode(0x0)
        assertIs<QuicError.NoError>(error)
        assertEquals(0x0L, error.code)
    }

    @Test
    fun fromTransportCode_internalError() {
        val error = QuicError.fromTransportCode(0x1)
        assertIs<QuicError.InternalError>(error)
        assertEquals(0x1L, error.code)
    }

    @Test
    fun fromTransportCode_connectionRefused() {
        val error = QuicError.fromTransportCode(0x2)
        assertIs<QuicError.ConnectionRefused>(error)
        assertEquals(0x2L, error.code)
    }

    @Test
    fun fromTransportCode_flowControlError() {
        val error = QuicError.fromTransportCode(0x3)
        assertIs<QuicError.FlowControlError>(error)
        assertEquals(0x3L, error.code)
    }

    @Test
    fun fromTransportCode_streamLimitError() {
        val error = QuicError.fromTransportCode(0x4)
        assertIs<QuicError.StreamLimitError>(error)
        assertEquals(0x4L, error.code)
    }

    @Test
    fun fromTransportCode_streamStateError() {
        val error = QuicError.fromTransportCode(0x5)
        assertIs<QuicError.StreamStateError>(error)
        assertEquals(0x5L, error.code)
    }

    @Test
    fun fromTransportCode_finalSizeError() {
        val error = QuicError.fromTransportCode(0x6)
        assertIs<QuicError.FinalSizeError>(error)
        assertEquals(0x6L, error.code)
    }

    @Test
    fun fromTransportCode_frameEncodingError() {
        val error = QuicError.fromTransportCode(0x7)
        assertIs<QuicError.FrameEncodingError>(error)
        assertEquals(0x7L, error.code)
    }

    @Test
    fun fromTransportCode_transportParameterError() {
        val error = QuicError.fromTransportCode(0x8)
        assertIs<QuicError.TransportParameterError>(error)
        assertEquals(0x8L, error.code)
    }

    @Test
    fun fromTransportCode_connectionIdLimitError() {
        val error = QuicError.fromTransportCode(0x9)
        assertIs<QuicError.ConnectionIdLimitError>(error)
        assertEquals(0x9L, error.code)
    }

    @Test
    fun fromTransportCode_protocolViolation() {
        val error = QuicError.fromTransportCode(0xA)
        assertIs<QuicError.ProtocolViolation>(error)
        assertEquals(0xAL, error.code)
    }

    @Test
    fun fromTransportCode_invalidToken() {
        val error = QuicError.fromTransportCode(0xB)
        assertIs<QuicError.InvalidToken>(error)
        assertEquals(0xBL, error.code)
    }

    @Test
    fun fromTransportCode_cryptoBufferExceeded() {
        val error = QuicError.fromTransportCode(0xD)
        assertIs<QuicError.CryptoBufferExceeded>(error)
        assertEquals(0xDL, error.code)
    }

    @Test
    fun fromTransportCode_keyUpdateError() {
        val error = QuicError.fromTransportCode(0xE)
        assertIs<QuicError.KeyUpdateError>(error)
        assertEquals(0xEL, error.code)
    }

    @Test
    fun fromTransportCode_aeadLimitReached() {
        val error = QuicError.fromTransportCode(0xF)
        assertIs<QuicError.AeadLimitReached>(error)
        assertEquals(0xFL, error.code)
    }

    @Test
    fun fromTransportCode_noViablePath() {
        val error = QuicError.fromTransportCode(0x10)
        assertIs<QuicError.NoViablePath>(error)
        assertEquals(0x10L, error.code)
    }

    // --- Crypto errors (0x100 + TLS alert) ---

    @Test
    fun fromTransportCode_cryptoError_handshakeFailure() {
        // TLS alert 40 = handshake_failure
        val error = QuicError.fromTransportCode(0x100L + 40)
        assertIs<QuicError.CryptoError>(error)
        assertEquals(40, error.tlsAlert)
        assertEquals(0x128L, error.code)
    }

    @Test
    fun fromTransportCode_cryptoError_certificateExpired() {
        // TLS alert 45 = certificate_expired
        val error = QuicError.fromTransportCode(0x100L + 45)
        assertIs<QuicError.CryptoError>(error)
        assertEquals(45, error.tlsAlert)
    }

    @Test
    fun fromTransportCode_cryptoError_rangeStart() {
        val error = QuicError.fromTransportCode(0x100L)
        assertIs<QuicError.CryptoError>(error)
        assertEquals(0, error.tlsAlert)
    }

    @Test
    fun fromTransportCode_cryptoError_rangeEnd() {
        val error = QuicError.fromTransportCode(0x1FFL)
        assertIs<QuicError.CryptoError>(error)
        assertEquals(0xFF, error.tlsAlert)
    }

    // --- Unknown codes ---

    @Test
    fun fromTransportCode_unknownCode_mapsToUnknownTransport_preservingCode() {
        val error = QuicError.fromTransportCode(0xFFFF)
        assertIs<QuicError.UnknownTransport>(error)
        // The wire code survives decoding instead of collapsing to InternalError.
        assertEquals(0xFFFFL, error.code)
    }

    @Test
    fun fromTransportCode_unassignedCodeAboveCryptoRange_mapsToUnknownTransport() {
        // 0x200 is above the CRYPTO_ERROR range (0x100..0x1ff) and currently unassigned.
        val error = QuicError.fromTransportCode(0x200)
        assertIs<QuicError.UnknownTransport>(error)
        assertEquals(0x200L, error.code)
    }

    @Test
    fun fromTransportCode_applicationError_0xC() {
        // RFC 9000 §20.1: 0x0c is APPLICATION_ERROR (transport-level), not reserved.
        val error = QuicError.fromTransportCode(0xC)
        assertIs<QuicError.TransportApplicationError>(error)
        assertEquals(0xCL, error.code)
    }

    // --- Direct construction ---

    @Test
    fun applicationError_preservesCode() {
        val error = QuicError.ApplicationError(42)
        assertEquals(42L, error.code)
        assertEquals(42L, error.applicationCode)
    }

    @Test
    fun platformError_hasNegativeCode() {
        val error = QuicError.PlatformError(RuntimeException("boom"))
        assertEquals(-1L, error.code)
        assertEquals("boom", error.cause.message)
    }

    @Test
    fun cryptoError_codeIncludesOffset() {
        val error = QuicError.CryptoError(48) // unknown_ca
        assertEquals(0x100L + 48, error.code)
    }

    // --- Thrown channel carries the structured reason ---

    @Test
    fun quicCloseException_isSocketClosedException_andCarriesError() {
        val ex = QuicCloseException(QuicConnectionEnd.Closed.ByUs.App(QuicError.ProtocolViolation), QuicCloseCircumstance.Ended)
        // Asked as every module's exception: the end of the connection, which has its kind...
        val failure = assertIs<FactsOf.Ours>(ex.failureFacts()).failure
        assertEquals("${ex.end.asEnd()}", "$failure")
        assertEquals<FailureKind>(FailureKind.stopped, failure.kind)
        // ...while the structured protocol reason survives the throw.
        assertIs<QuicError.ProtocolViolation>(ex.quicError)
        // ...and the message renders the typed reason and its hex code; the end stays the source of truth.
        assertEquals("connection closed [local: ProtocolViolation (0xa)]", ex.message)
    }

    @Test
    fun quicCloseException_keepsWhichSideClosedTheConnection() {
        // The same error code, thrown for opposite reasons: "we sent a bad frame" and "the peer rejected ours" have
        // opposite fixes.
        val byPeer =
            QuicCloseException(
                QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.ProtocolViolation, QuicCloseFrameType.NotNamed, ""),
                QuicCloseCircumstance.Ended,
            )
        val byLocal = QuicCloseException(QuicConnectionEnd.Closed.ByUs.App(QuicError.ProtocolViolation), QuicCloseCircumstance.Ended)

        assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(byPeer.end)
        assertIs<QuicConnectionEnd.Closed.ByUs.App>(byLocal.end)
        // The error alone cannot tell them apart, which is why it is not the thing to branch on.
        assertEquals(byPeer.quicError, byLocal.quicError)
        // The rendering says the side too, so a device log line is self-sufficient.
        assertEquals("connection closed [peer: transport ProtocolViolation (0xa), no frame named, no reason]", byPeer.message)
        assertEquals("connection closed [local: ProtocolViolation (0xa)]", byLocal.message)
    }

    @Test
    fun quicCloseException_unexplainedTeardown_saysSo() {
        // No CONNECTION_CLOSE and no timeout: it folds to NoError for callers reading the code, and the message names the
        // end, so a log line does not read as a polite goodbye.
        val ex = QuicCloseException(QuicConnectionEnd.Network.Gone.NoNetwork, QuicCloseCircumstance.Ended)
        assertEquals("connection closed [network: NoNetwork]", ex.message)
        assertEquals(QuicError.NoError, ex.quicError)
    }

    @Test
    fun quicCloseException_closeWithNoError_doesNotAppendNoError() {
        val ex = QuicCloseException(QuicConnectionEnd.Closed.ByUs.ServerStopped(QuicCloseNotice.Sent), QuicCloseCircumstance.Ended)
        assertEquals("connection closed", ex.message)
        assertEquals(QuicError.NoError, ex.quicError)
    }

    // --- describe(): human rendering of the exhaustive type ---

    @Test
    fun describe_includesTypeAndHexCode() {
        assertEquals("ProtocolViolation (0xa)", QuicError.ProtocolViolation.describe())
        assertEquals("NoError (0x0)", QuicError.NoError.describe())
        // Application + crypto codes render their numeric code in hex too.
        assertEquals("ApplicationError(applicationCode=256) (0x100)", QuicError.ApplicationError(0x100).describe())
    }

    // --- Decoder/type consistency (guards against the 0x0c-style drift bug) ---

    @Test
    fun fromTransportCode_everyAssignedTransportCode_roundTrips() {
        // RFC 9000 §20.1 assigns every transport code in the contiguous range 0x00..0x10.
        // Each must decode to a value that reports that same code, and none may fall through
        // to UnknownTransport. This catches drift between a variant's declared `code` and the
        // `fromTransportCode` branch that should produce it — exactly the gap that left 0x0c
        // (APPLICATION_ERROR) silently decoding to the wrong type before it was added.
        for (code in 0x0L..0x10L) {
            val hex = "0x${code.toString(16)}"
            val error = QuicError.fromTransportCode(code)
            assertTrue(
                error !is QuicError.UnknownTransport,
                "$hex is RFC-assigned but decoded to UnknownTransport — missing fromTransportCode branch",
            )
            assertEquals(code, error.code, "$hex must round-trip to a value reporting the same code")
        }
    }

    @Test
    fun fromTransportCode_cryptoErrorRange_roundTripsAcrossWholeRange() {
        // The CRYPTO_ERROR range 0x0100..0x01ff (0x100 + TLS alert) must map to CryptoError
        // and preserve the code across the entire range, not just the sampled endpoints above.
        for (code in 0x100L..0x1FFL) {
            val error = QuicError.fromTransportCode(code)
            assertIs<QuicError.CryptoError>(error)
            assertEquals(code, error.code)
        }
    }

    /** A CONNECTION_CLOSE carries its code as a varint (RFC 9000 section 19.19): an error with a code that is none is refused where it is made. */
    @Test
    fun anErrorWhoseCodeNoFrameCanCarryIsNotMade() {
        val largest = QuicAppErrorCode.MAX_VARINT
        for (code in listOf(-1L, -5L, Long.MIN_VALUE, largest + 1, Long.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException>("application $code") { QuicError.ApplicationError(code) }
            assertFailsWith<IllegalArgumentException>("transport $code") { QuicError.UnknownTransport(code) }
        }
        assertFailsWith<IllegalArgumentException> { QuicError.CryptoError(Int.MIN_VALUE) }
        for (code in listOf(0L, largest)) assertEquals(code, QuicError.ApplicationError(code).code)
    }
}
