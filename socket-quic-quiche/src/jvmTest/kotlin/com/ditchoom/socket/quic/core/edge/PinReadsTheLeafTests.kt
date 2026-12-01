package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.socket.CertificateHashPinningFailure
import com.ditchoom.socket.quic.CertificateHash
import com.ditchoom.socket.quic.CheckClose
import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.MAX_CERT_CAPACITY
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.core.conn.ChainGap
import com.ditchoom.socket.quic.core.conn.PeerChain
import com.ditchoom.socket.quic.verifyServerAfterHandshake
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A pin is checked against the server's leaf alone: a client that pins and checks no chain is never refused for the
 * chain's length, and each way the leaf cannot be read is refused as the pin's own reason.
 */
class PinReadsTheLeafTests {
    private val pinned = QuicOptions(alpnProtocols = listOf("test"), serverCertificateHashes = listOf(zeroHash()))

    @Test
    fun aWrongPinOnAChainTooLongIsRefusedAsTheHashMismatchItIs() {
        val refusal = assertIs<ServerCertificateRefusal.Pin>(refusalOf(kept(PeerChain.Incomplete(ChainGap.TooLong))))
        assertIs<CertificateHashPinningFailure.HashMismatch>(refusal.failure, "the pin read the leaf: ${refusal.failure}")
    }

    @Test
    fun aLeafOverTheLimitIsRefusedAsThePinsCertificateTooLarge() {
        val length = MAX_CERT_CAPACITY + 1
        val refusal = assertIs<ServerCertificateRefusal.Pin>(refusalOf(kept(PeerChain.Incomplete(ChainGap.TooLarge(length)))))
        assertEquals<CertificateHashPinningFailure>(CertificateHashPinningFailure.CertificateTooLarge(length, MAX_CERT_CAPACITY), refusal.failure)
    }

    @Test
    fun aServerThatPresentedNoLeafIsRefusedAsThePinsNoPeerCertificate() {
        val refusal = assertIs<ServerCertificateRefusal.Pin>(refusalOf(kept(PeerChain.Copied(emptyList()))))
        assertEquals<CertificateHashPinningFailure>(CertificateHashPinningFailure.NoPeerCertificate, refusal.failure)
    }

    private fun kept(chain: PeerChain) = KeptChain().also { it.keep(chain) }

    /** The refusal the check of [chain] under [pinned] closes with. */
    private fun refusalOf(chain: KeptChain): ServerCertificateRefusal =
        runBlocking {
            var closed: CheckClose = CheckClose.Abandoned
            runCatching {
                verifyServerAfterHandshake(
                    "localhost",
                    pinned,
                    QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
                    BufferFactory.deterministic(),
                    HandshakeBudget(10.seconds, TimeSource.Monotonic.markNow()),
                    chain::copy,
                ) { closed = it }
            }
            assertIs<CheckClose.Refused>(closed, "the check refused the server").refusal
        }

    private fun zeroHash(): CertificateHash =
        CertificateHash(
            BufferFactory.deterministic().allocate(32).apply {
                repeat(32) { writeByte(0) }
                resetForRead()
            },
        )
}
