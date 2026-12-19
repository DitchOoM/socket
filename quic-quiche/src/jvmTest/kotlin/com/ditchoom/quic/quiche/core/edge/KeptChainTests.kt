package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.quiche.MAX_CERT_CAPACITY
import com.ditchoom.quic.quiche.MAX_CHAIN_LENGTH
import com.ditchoom.quic.quiche.PeerCertPosition
import com.ditchoom.quic.quiche.core.conn.ChainGap
import com.ditchoom.quic.quiche.core.conn.LeafPart
import com.ditchoom.quic.quiche.core.conn.PeerChain
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * A client's kept chain is read only while kept whole, freed exactly once whichever of its arrival and its letting go
 * comes first, and every way of not being kept whole reads, for a certificate of the chain, as the rejection a check of
 * it comes to.
 */
class KeptChainTests {
    private val factory = FreeCountingFactory(BufferFactory.deterministic(), setOf(FreeCountingFactory.Site.Core))

    @Test
    fun aKeptChainIsReadAndFreedOnceWhenLetGo() {
        val kept = KeptChain()
        kept.keep(PeerChain.Copied(listOf(certificate(LEAF))))
        assertEquals(LEAF, kept.copy(PeerCertPosition.InChain(0), BufferFactory.deterministic().allocate(LEAF.bytes), LEAF))
        kept.letGo()
        kept.letGo()
        assertEquals(listOf(1), factory.edgeBuffers().map { it.frees.get() }, "freed once, however often let go")
    }

    @Test
    fun aChainThatArrivesAfterItWasLetGoIsFreedOnArrival() {
        val kept = KeptChain()
        kept.letGo()
        kept.keep(PeerChain.Copied(listOf(certificate(LEAF))))
        assertEquals(listOf(1), factory.edgeBuffers().map { it.frees.get() })
        assertEquals(PeerCertificateRejection.NoPeerCertificate, rejectionOf(kept), "a chain let go is never read")
    }

    @Test
    fun aChainReadAfterItWasLetGoIsRefused() {
        val kept = KeptChain()
        kept.keep(PeerChain.Copied(listOf(certificate(LEAF))))
        kept.letGo()
        assertEquals(PeerCertificateRejection.NoPeerCertificate, rejectionOf(kept))
    }

    @Test
    fun everyChainNotKeptWholeReadsAsItsRejection() {
        assertEquals(PeerCertificateRejection.NoPeerCertificate, rejectionOf(KeptChain()), "none delivered")
        assertEquals(PeerCertificateRejection.NoPeerCertificate, rejectionOf(kept(PeerChain.Copied(emptyList()))), "none presented")
        assertEquals(PeerCertificateRejection.NoPeerCertificate, rejectionOf(kept(PeerChain.NotCopied)), "none copied")
        assertEquals<PeerCertificateRejection>(
            PeerCertificateRejection.ChainTooLong(MAX_CHAIN_LENGTH),
            rejectionOf(kept(PeerChain.Incomplete(ChainGap.TooLong, LeafPart.Absent))),
        )
        assertEquals<PeerCertificateRejection>(
            PeerCertificateRejection.CertificateTooLarge((MAX_CERT_CAPACITY + 1).bytes, MAX_CERT_CAPACITY.bytes),
            rejectionOf(kept(PeerChain.Incomplete(ChainGap.TooLarge(MAX_CERT_CAPACITY + 1), LeafPart.Absent))),
        )
        assertEquals(
            PeerCertificateRejection.NoPeerCertificate,
            rejectionOf(kept(PeerChain.Incomplete(ChainGap.Unreadable, LeafPart.Absent))),
        )
    }

    private fun kept(chain: PeerChain) = KeptChain().also { it.keep(chain) }

    private fun rejectionOf(kept: KeptChain): PeerCertificateRejection =
        assertIs<TransportFailure.Tls.ServerCertificateRejected>(
            assertFailsWith<TransportException> {
                kept.copy(PeerCertPosition.InChain(0), BufferFactory.deterministic().allocate(LEAF.bytes), LEAF)
            }.failure,
        ).rejection

    /** A certificate of [size] bytes, from a core frame of the counting factory, so its frees are counted. */
    private fun certificate(size: Int) = factory.allocate(size.bytes)

    private companion object {
        const val LEAF = 64
    }
}
