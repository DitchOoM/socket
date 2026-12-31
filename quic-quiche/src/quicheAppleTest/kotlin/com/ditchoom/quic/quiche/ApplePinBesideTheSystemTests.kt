package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.core.conn.PeerChain
import com.ditchoom.quic.quiche.core.edge.KeptChain
import com.ditchoom.quic.quiche.core.edge.Until
import com.ditchoom.quic.quiche.core.edge.applyClientOptions
import com.ditchoom.quic.quiche.core.edge.bytesOf
import com.ditchoom.quic.quiche.core.edge.mint
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.SystemTrustFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.SystemTrustVerdict
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * [QuicCertificateCheck.Required] with the system's roots and a pin: the system judges the chain, whatever vouches for it there (a company's
 * authority too), and the pin is compared with the same chain's leaf. Both have to accept. The system's answer is given here: no
 * keychain and no trust setting is touched.
 */
class ApplePinBesideTheSystemTests {
    private val refused = SystemTrustVerdict.Untrusted(SystemTrustFailure.RefusedWithoutError)

    private fun besidePinOf(certificate: PeerCertificate) =
        QuicClientOptions.Default.withCertificateCheck(
            QuicCertificateCheck.Required.Default.withPins(LeafPins.AnyOf.of(certificate.hash)),
        )

    /** How the check of a server that showed [served] came out, and the leaves the system was asked about. */
    private class Checked(
        val close: List<CheckClose>,
        val asked: List<ByteArray>,
    )

    private suspend fun checked(
        served: PeerCertificate,
        options: QuicClientOptions,
        system: SystemTrustVerdict,
    ): Checked {
        val closed = ArrayList<CheckClose>()
        val asked = ArrayList<ByteArray>()
        // Asked only where the options have the system judge; elsewhere the chain is BoringSSL's, in the handshake.
        val trust =
            when (platformChainTrust(options)) {
                PlatformChainTrust.InHandshake -> PlatformChainTrust.InHandshake
                is PlatformChainTrust.AfterHandshake ->
                    PlatformChainTrust.AfterHandshake { _, chain ->
                        asked += bytesOf(chain.first())
                        system
                    }
            }
        val memory = BufferFactory.deterministic()
        val chain = KeptChain().also { it.keep(PeerChain.Copied(listOf(copyOf(served, memory)))) }
        try {
            verifyServerAfterHandshake(
                "localhost",
                options,
                QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
                memory,
                HandshakeBudget(10.seconds, Until.after(10.seconds, HandClock().clocks())),
                chain::copy,
                trust,
            ) { closed += it }
        } catch (refused: Exception) {
            // The refusal is what the connection is closed with.
            if (closed.isEmpty()) throw refused
        }
        return Checked(closed, asked)
    }

    private fun copyOf(
        served: PeerCertificate,
        memory: BufferFactory,
    ) = served.der().let { der ->
        memory.allocate(der.remaining().bytes).apply {
            write(der)
            resetForRead()
        }
    }

    @Test
    fun anAuthorityOnlyTheSystemKnowsAndTheRightPinPass() =
        recordedBlocking {
            mint().use { served ->
                val passed = checked(served, besidePinOf(served), SystemTrustVerdict.Trusted { emptyList() })
                assertEquals(emptyList(), passed.close)
                assertContentEquals(bytesOf(served.der()), passed.asked.single(), "the system is asked about the pinned leaf's own chain")
            }
        }

    @Test
    fun theWrongPinIsRefusedAsAPinThoughTheSystemAccepts() =
        recordedBlocking {
            mint().use { served ->
                mint().use { other ->
                    val close = checked(served, besidePinOf(other), SystemTrustVerdict.Trusted { emptyList() }).close.single()
                    assertIs<TrustFailure.Pin>(assertIs<CheckClose.Refused>(close).refusal).let { }
                }
            }
        }

    @Test
    fun aChainTheSystemRefusesIsRefusedThoughThePinIsRight() =
        recordedBlocking {
            mint().use { served ->
                val close = checked(served, besidePinOf(served), refused).close.single()
                assertIs<TrustFailure.Chain>(assertIs<CheckClose.Refused>(close).refusal).let { }
            }
        }

    /** BoringSSL, which knows no roots here, is told to leave the chain alone; it would refuse a company's authority in the handshake. */
    @Test
    fun boringSslDoesNotJudgeAChainTheSystemJudges() =
        recordedBlocking {
            mint().use { served ->
                val verifies = ArrayList<Boolean>()
                val calls =
                    object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                        override fun verifyPeer(v: Boolean) {
                            verifies += v
                        }
                    }
                applyClientOptions(besidePinOf(served), calls)
                assertEquals(false, verifies.last())
            }
        }
}
