package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.CertificateHashPinningFailure
import com.ditchoom.socket.quic.CheckClose
import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.MAX_CERT_CAPACITY
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.core.conn.ChainGap
import com.ditchoom.socket.quic.core.conn.LeafPart
import com.ditchoom.socket.quic.core.conn.PeerChain
import com.ditchoom.socket.quic.trust.CertificateHash
import com.ditchoom.socket.quic.verifyServerAfterHandshake
import com.ditchoom.socket.testkit.flight.recordedBlocking
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A pin is checked against the server's leaf alone: a client that pins and checks no chain is never refused for the
 * chain's length, and each way the leaf cannot be read is refused as the pin's own reason.
 */
class PinReadsTheLeafTests {
    private val pinned =
        QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test")), serverCertificateHashes = listOf(zeroHash()))

    @Test
    fun aMatchingPinPassesAChainTooLongThatNoCheckReads() {
        val leaf = pinnedLeaf()
        val options = pinned.copy(serverCertificateHashes = listOf(CertificateHash(certificate(sha256(leaf)))))
        val chain = kept(PeerChain.Incomplete(ChainGap.TooLong, LeafPart.Copied(certificate(leaf))))
        recordedBlocking {
            check(
                chain,
                options,
            ) { throw AssertionError("the pinned leaf passed; the chain's length is no pin's concern: $it") }
        }
    }

    @Test
    fun aWrongPinOnAChainTooLongIsRefusedAsTheHashMismatchItIs() {
        val refusal =
            assertIs<ServerCertificateRefusal.Pin>(
                refusalOf(kept(PeerChain.Incomplete(ChainGap.TooLong, LeafPart.Copied(certificate(byteArrayOf(1, 2, 3)))))),
            )
        assertIs<CertificateHashPinningFailure.HashMismatch>(refusal.failure, "the pin read the leaf: ${refusal.failure}")
    }

    @Test
    fun aLeafOverTheLimitIsRefusedAsThePinsCertificateTooLarge() {
        val length = MAX_CERT_CAPACITY + 1
        val refusal =
            assertIs<ServerCertificateRefusal.Pin>(
                refusalOf(kept(PeerChain.Incomplete(ChainGap.TooLarge(length), LeafPart.TooLarge(length)))),
            )
        assertEquals<CertificateHashPinningFailure>(
            CertificateHashPinningFailure.CertificateTooLarge(length, MAX_CERT_CAPACITY),
            refusal.failure,
        )
    }

    @Test
    fun aServerThatPresentedNoLeafIsRefusedAsThePinsNoPeerCertificate() {
        val refusal = assertIs<ServerCertificateRefusal.Pin>(refusalOf(kept(PeerChain.Copied(emptyList()))))
        assertEquals<CertificateHashPinningFailure>(CertificateHashPinningFailure.NoPeerCertificate, refusal.failure)
    }

    private fun kept(chain: PeerChain) = KeptChain().also { it.keep(chain) }

    /** The refusal the check of [chain] under [pinned] closes with. */
    private fun refusalOf(chain: KeptChain): ServerCertificateRefusal =
        assertIs<CheckClose.Refused>(closeOf(chain, pinned), "the check refused the server").refusal

    /** How the check of [chain] under [options] closed the connection: [CheckClose.Abandoned] where it did not. */
    private fun closeOf(
        chain: KeptChain,
        options: QuicOptions,
    ): CheckClose =
        recordedBlocking {
            var closed: CheckClose = CheckClose.Abandoned
            runCatching { check(chain, options) { closed = it } }
            closed
        }

    private suspend fun check(
        chain: KeptChain,
        options: QuicOptions,
        closeWith: suspend (CheckClose) -> Unit,
    ) = verifyServerAfterHandshake(
        "localhost",
        options,
        QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
        BufferFactory.deterministic(),
        HandshakeBudget(10.seconds, TimeSource.Monotonic.markNow()),
        chain::copy,
        closeWith,
    )

    /** The W3C-conformant pinned leaf the build mints, as DER. */
    private fun pinnedLeaf(): ByteArray {
        val stream = assertNotNull(this::class.java.classLoader.getResourceAsStream("certs/pinned.crt"), "certs/pinned.crt")
        val cert = stream.use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        return cert.encoded
    }

    private fun sha256(der: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(der)

    private fun certificate(der: ByteArray) =
        BufferFactory.deterministic().allocate(der.size).apply {
            writeBytes(der)
            resetForRead()
        }

    private fun zeroHash(): CertificateHash =
        CertificateHash(
            BufferFactory.deterministic().allocate(32).apply {
                repeat(32) { writeByte(0) }
                resetForRead()
            },
        )
}
