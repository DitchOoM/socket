package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.PeerMigration
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.LeafCert
import com.ditchoom.quic.quiche.MAX_CERT_CAPACITY
import com.ditchoom.quic.quiche.MAX_CHAIN_LENGTH
import com.ditchoom.quic.quiche.PeerCertPosition
import com.ditchoom.quic.quiche.copiedLeaf
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.quic.quiche.managedCopy
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.time.Duration

/** Whether a connection's handshake completed, and with it what it settled. Carried by the connection's end. */
internal sealed interface HandshakeFate {
    data object NotCompleted : HandshakeFate

    class Completed(
        val facts: HandshakeFacts,
    ) : HandshakeFate
}

/**
 * What a completed handshake settled, read out of quiche once, inside, when it completed: the negotiated ALPN, how it
 * used a session ticket, the peer's leaf certificate, whether the peer agreed to carry datagrams, and how it went. Immutable; any thread
 * reads it, the connection ended or not.
 */
internal class HandshakeFacts(
    val alpn: ApplicationProtocol,
    val resumption: QuicResumptionOutcome,
    val leaf: LeafCert,
    /** Whether the peer agreed to carry datagrams, read from its transport parameters. */
    val datagrams: Negotiation,
    /** What the peer said of moving, read from its transport parameters. */
    val moves: PeerMigration,
    /** How the handshake went, as of its completion: what a connect that fails after it reports of it. */
    val went: HandshakeWent,
)

/** How a completed handshake went: the first round trip it measured, what it assumed before, on which link, and quiche's probes. */
internal class HandshakeWent(
    val firstSample: RttSample,
    val prior: Duration,
    val link: LinkClass,
    val probes: Int,
)

/**
 * Whether a completed handshake copies the peer's certificate chain out of quiche: a client whose server is checked
 * after the handshake does, into memory of [Copied.factory]; one checked in the handshake, and a server, do not.
 */
internal sealed interface ChainSource {
    data object NotAsked : ChainSource

    class Copied(
        val factory: BufferFactory,
    ) : ChainSource
}

/** Why the peer's chain could not be copied whole. */
internal sealed interface ChainGap {
    /** More than [MAX_CHAIN_LENGTH] certificates. */
    data object TooLong : ChainGap

    /** A certificate of [length] bytes, over [MAX_CERT_CAPACITY]. */
    class TooLarge(
        val length: Int,
    ) : ChainGap

    /** quiche gave less than it said it held, or the factory's memory has no address quiche can write to. */
    data object Unreadable : ChainGap
}

/** The certificates the peer sent, as the completed handshake copied them out of quiche. Its holder frees it once. */
internal sealed interface PeerChain {
    /** Nothing checks the server after the handshake, so nothing was copied. */
    data object NotCopied : PeerChain

    /** Every certificate, leaf first, each in memory of its own; empty when the peer sent none. */
    class Copied(
        private val certificates: List<PlatformBuffer>,
    ) : PeerChain {
        /**
         * Copies the certificate at [position] into [der] at 0 when it fits in [capacity]; its length either way, or 0
         * past the end (quiche's snprintf contract, which every verification reads).
         */
        fun copy(
            position: PeerCertPosition,
            der: PlatformBuffer,
            capacity: Int,
        ): Int {
            val index =
                when (position) {
                    is PeerCertPosition.Leaf -> 0
                    is PeerCertPosition.InChain -> position.index
                }
            if (index !in certificates.indices) return 0
            return copyCertificate(certificates[index], der, capacity)
        }

        /** The certificates' count: none means the peer presented no chain. */
        fun size(): Int = certificates.size

        /** The certificates, each in memory the garbage collector frees, so that a judge is lent nothing of this chain's. */
        fun managedCopies(): List<PlatformBuffer> = certificates.map { it.managedCopy() }

        fun release() {
            for (certificate in certificates) certificate.freeNativeMemory()
        }

        /** A copy of the leaf, the first certificate; the chain holds one. */
        fun leaf(): LeafCert = copiedLeaf(certificates[0])
    }

    /** The chain could not be copied whole, as [gap] says; of it only its [leaf] is kept, for a pin to read. */
    class Incomplete(
        val gap: ChainGap,
        val leaf: LeafPart,
    ) : PeerChain {
        /** Copies the leaf into [der] at 0 when it fits in [capacity]; its length either way, or 0 when none was read. */
        fun copyLeaf(
            der: PlatformBuffer,
            capacity: Int,
        ): Int =
            when (leaf) {
                is LeafPart.Copied -> copyCertificate(leaf.certificate, der, capacity)
                is LeafPart.TooLarge -> leaf.length
                is LeafPart.Absent -> 0
            }
    }
}

/** The leaf of a chain not copied whole: copied, over [MAX_CERT_CAPACITY] at [TooLarge.length] bytes, or not read. */
internal sealed interface LeafPart {
    class Copied(
        val certificate: PlatformBuffer,
    ) : LeafPart

    class TooLarge(
        val length: Int,
    ) : LeafPart

    data object Absent : LeafPart
}

/** Copies [certificate] into [der] at 0 when it fits in [capacity]; its length either way (quiche's snprintf contract). */
private fun copyCertificate(
    certificate: PlatformBuffer,
    der: PlatformBuffer,
    capacity: Int,
): Int {
    val length = certificate.remaining()
    if (length <= capacity) {
        der.position(0)
        certificate.copyRemainingTo(der)
        der.position(0)
    }
    return length
}

/** Frees what [this] chain holds. */
internal fun PeerChain.free() =
    when (this) {
        is PeerChain.Copied -> release()
        is PeerChain.Incomplete ->
            when (val leaf = leaf) {
                is LeafPart.Copied -> leaf.certificate.freeNativeMemory()
                is LeafPart.TooLarge, is LeafPart.Absent -> Unit
            }
        is PeerChain.NotCopied -> Unit
    }

/**
 * Inside, once, at completion, as [source] says. Each certificate's length is asked with no room at [probe], which quiche
 * then never writes; one past [MAX_CHAIN_LENGTH] is asked for, so a longer chain is seen as such. What was copied is
 * freed unless the whole chain was, whatever ends the copy, but for the leaf a chain not copied whole keeps.
 */
internal fun peerChainOf(
    source: ChainSource,
    q: QuicheConnRef,
    probe: NativeBytes,
): PeerChain =
    when (source) {
        is ChainSource.NotAsked -> PeerChain.NotCopied
        is ChainSource.Copied -> {
            val kept = ArrayList<PlatformBuffer>()
            var chain: PeerChain = PeerChain.Incomplete(ChainGap.Unreadable, LeafPart.Absent)
            try {
                chain = copyInto(kept, q, probe, source.factory)
                chain
            } finally {
                if (chain !is PeerChain.Copied) for (certificate in kept) certificate.freeNativeMemory()
            }
        }
    }

private fun copyInto(
    kept: MutableList<PlatformBuffer>,
    q: QuicheConnRef,
    probe: NativeBytes,
    factory: BufferFactory,
): PeerChain {
    for (index in 0..MAX_CHAIN_LENGTH) {
        val length = q.api.connPeerCertChainAt(q.handle, index, probe.address, 0)
        if (length <= 0) break
        if (index == MAX_CHAIN_LENGTH) return PeerChain.Incomplete(ChainGap.TooLong, leafOf(kept))
        if (length > MAX_CERT_CAPACITY) {
            val leaf = if (index == 0) LeafPart.TooLarge(length) else leafOf(kept)
            return PeerChain.Incomplete(ChainGap.TooLarge(length), leaf)
        }
        val certificate = factory.allocate(length.bytes)
        kept += certificate
        val read =
            when (val at = NativeBytes.addressOf(certificate)) {
                is ReadAddress.NotAddressable -> 0
                is ReadAddress.At -> q.api.connPeerCertChainAt(q.handle, index, at.address, length)
            }
        if (read != length) return PeerChain.Incomplete(ChainGap.Unreadable, if (index == 0) LeafPart.Absent else leafOf(kept))
        certificate.position(0)
        certificate.setLimit(length)
    }
    return PeerChain.Copied(kept.toList())
}

/** The leaf, the first of [kept], taken out of it: the incomplete chain keeps it, and the copy frees the rest. */
private fun leafOf(kept: MutableList<PlatformBuffer>): LeafPart = LeafPart.Copied(kept.removeAt(0))

/**
 * Inside, once, at completion: a copy of the peer's leaf certificate, from [chain] when it was copied and from
 * quiche otherwise. A peer that presented none, a client of a server here, is [LeafCert.NotPresented].
 */
internal fun peerLeafOf(
    chain: PeerChain,
    q: QuicheConnRef,
    probe: NativeBytes,
    factory: BufferFactory,
): LeafCert {
    when (chain) {
        is PeerChain.Copied -> if (chain.size() > 0) return chain.leaf()
        is PeerChain.NotCopied, is PeerChain.Incomplete -> Unit
    }
    val length = q.api.connPeerCertChainAt(q.handle, 0, probe.address, 0)
    if (length <= 0) return LeafCert.NotPresented
    val der = factory.allocate(length.bytes)
    try {
        val read =
            when (val at = NativeBytes.addressOf(der)) {
                is ReadAddress.NotAddressable -> 0
                is ReadAddress.At -> q.api.connPeerCertChainAt(q.handle, 0, at.address, length)
            }
        if (read != length) return LeafCert.NotPresented
        der.position(0)
        der.setLimit(length)
        return copiedLeaf(der)
    } finally {
        der.freeNativeMemory()
    }
}
