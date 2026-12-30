package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.CheckClose
import com.ditchoom.quic.quiche.HandshakeBudget
import com.ditchoom.quic.quiche.MAX_CERT_CAPACITY
import com.ditchoom.quic.quiche.core.conn.ChainGap
import com.ditchoom.quic.quiche.core.conn.LeafPart
import com.ditchoom.quic.quiche.core.conn.PeerChain
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.verifyServerAfterHandshake
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateHash
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * A pin is checked against the server's leaf alone: a client that pins and checks no chain is never refused for the
 * chain's length, and each way the leaf cannot be read is refused as the pin's own reason.
 */
class PinReadsTheLeafTests {
    private val pinned =
        QuicClientOptions.Default
            .withApplicationProtocols(
                listOf(ApplicationProtocol("test")),
            ).withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(zeroHash())))

    @Test
    fun aMatchingPinPassesAChainTooLongThatNoCheckReads() {
        val leaf = pinnedLeaf()
        val options =
            pinned.withCertificateCheck(
                QuicCertificateCheck.PinnedOnly.of(
                    LeafPins.AnyOf.of(
                        CertificateHash
                            .sha256(
                                certificate(sha256(leaf)),
                            ).fold({
                                it
                            }, { error("$it") }),
                    ),
                ),
            )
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
            assertIs<TrustFailure.Pin>(
                refusalOf(kept(PeerChain.Incomplete(ChainGap.TooLong, LeafPart.Copied(certificate(byteArrayOf(1, 2, 3)))))),
            )
        assertIs<CertificateHashPinningFailure.HashMismatch>(refusal.failure, "the pin read the leaf: ${refusal.failure}")
    }

    @Test
    fun aLeafOverTheLimitIsRefusedAsThePinsCertificateTooLarge() {
        val length = MAX_CERT_CAPACITY + 1
        val refusal =
            assertIs<TrustFailure.Pin>(
                refusalOf(kept(PeerChain.Incomplete(ChainGap.TooLarge(length), LeafPart.TooLarge(length)))),
            )
        assertEquals<CertificateHashPinningFailure>(
            CertificateHashPinningFailure.CertificateTooLarge(length.bytes, MAX_CERT_CAPACITY.bytes),
            refusal.failure,
        )
    }

    @Test
    fun aServerThatPresentedNoLeafIsRefusedAsThePinsNoPeerCertificate() {
        val refusal = assertIs<TrustFailure.Pin>(refusalOf(kept(PeerChain.Copied(emptyList()))))
        assertEquals<CertificateHashPinningFailure>(CertificateHashPinningFailure.NoPeerCertificate, refusal.failure)
    }

    private fun kept(chain: PeerChain) = KeptChain().also { it.keep(chain) }

    /** The refusal the check of [chain] under [pinned] closes with. */
    private fun refusalOf(chain: KeptChain): TrustFailure =
        assertIs<CheckClose.Refused>(closeOf(chain, pinned), "the check refused the server").refusal

    /** How the check of [chain] under [options] closed the connection: [CheckClose.Abandoned] where it did not. */
    private fun closeOf(
        chain: KeptChain,
        options: QuicClientOptions,
    ): CheckClose =
        recordedBlocking {
            var closed: CheckClose = CheckClose.Abandoned
            runCatching { check(chain, options) { closed = it } }
            closed
        }

    private suspend fun check(
        chain: KeptChain,
        options: QuicClientOptions,
        closeWith: suspend (CheckClose) -> Unit,
    ) = verifyServerAfterHandshake(
        "localhost",
        options,
        QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
        BufferFactory.deterministic(),
        HandshakeBudget(10.seconds, Until.after(10.seconds, HandClock().clocks())),
        chain::copy,
        closeWith = closeWith,
    )

    /** The W3C-conformant pinned leaf the build mints, as DER. */
    private fun pinnedLeaf(): ByteArray {
        val stream = assertNotNull(this::class.java.classLoader.getResourceAsStream("certs/pinned.crt"), "certs/pinned.crt")
        val cert = stream.use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        return cert.encoded
    }

    private fun sha256(der: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(der)

    private fun certificate(der: ByteArray) =
        BufferFactory.deterministic().allocate(der.size.bytes).apply {
            writeBytes(der)
            resetForRead()
        }

    private fun zeroHash(): CertificateHash =
        CertificateHash
            .sha256(
                BufferFactory.deterministic().allocate(32.bytes).apply {
                    repeat(32) { writeByte(0) }
                    resetForRead()
                },
            ).fold({ it }, { error("$it") })
}
