@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.MAX_CERT_CAPACITY
import com.ditchoom.quic.quiche.MAX_CHAIN_LENGTH
import com.ditchoom.quic.quiche.PeerCertPosition
import com.ditchoom.quic.quiche.core.conn.ChainGap
import com.ditchoom.quic.quiche.core.conn.PeerChain
import com.ditchoom.quic.quiche.core.conn.free
import com.ditchoom.transport.PeerCertificateRejection
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a connection's server certificates go once its handshake completed: a client keeps them for its check. */
internal sealed interface ChainHome {
    /** A server's: it checks no certificate of its client. */
    data object NotKept : ChainHome

    class Kept(
        val chain: KeptChain,
    ) : ChainHome
}

/** What a peer presented as its chain. */
internal sealed interface Presented {
    /** No certificate. */
    data object Nothing : Presented

    /** The certificates, the peer's own first. */
    class Chain(
        val certificates: List<PlatformBuffer>,
    ) : Presented

    /** A chain that is not whole, or was not kept: nothing can be judged, and that is [rejection]. */
    class Unjudgeable(
        val rejection: PeerCertificateRejection,
    ) : Presented
}

/** Where a client's copy of its server's chain stands: not delivered yet, kept, or let go (freed, or freed on arrival). */
private sealed interface ChainHold {
    data object Waiting : ChainHold

    class Kept(
        val chain: PeerChain,
    ) : ChainHold

    data object LetGo : ChainHold
}

/**
 * A client's server certificates, as its completed handshake copied them, kept for the connect that checks the server,
 * which lets them go once done, the connection ended or not. A chain that arrives after it was let go is freed at once.
 * The loop keeps it; the connect alone reads it and lets it go, after its reads.
 */
@Published
internal class KeptChain {
    private val hold = AtomicReference<ChainHold>(ChainHold.Waiting)

    /** Inside, once: the handshake completed with [chain]. */
    fun keep(chain: PeerChain) {
        if (!hold.compareAndSet(ChainHold.Waiting, ChainHold.Kept(chain))) chain.free()
    }

    /**
     * The certificate at [position], with quiche's snprintf contract. The leaf, which a pin reads, is read alone: 0 when
     * none was presented or kept, its length alone when it is over the limit. A chain that is not kept whole (none
     * delivered, none presented, cut short, or let go) raises, for any certificate in it, the rejection a check of it
     * would come to, so no chain check passes without the certificates it reads.
     */
    fun copy(
        position: PeerCertPosition,
        der: PlatformBuffer,
        capacity: Int,
    ): Int =
        when (position) {
            is PeerCertPosition.Leaf -> leaf(der, capacity)
            is PeerCertPosition.InChain -> inChain(position, der, capacity)
        }

    private fun leaf(
        der: PlatformBuffer,
        capacity: Int,
    ): Int =
        when (val now = hold.load()) {
            is ChainHold.Kept ->
                when (val chain = now.chain) {
                    is PeerChain.Copied -> chain.copy(PeerCertPosition.Leaf, der, capacity)
                    is PeerChain.Incomplete -> chain.copyLeaf(der, capacity)
                    is PeerChain.NotCopied -> 0
                }
            is ChainHold.Waiting, is ChainHold.LetGo -> 0
        }

    private fun inChain(
        position: PeerCertPosition.InChain,
        der: PlatformBuffer,
        capacity: Int,
    ): Int =
        when (val now = hold.load()) {
            is ChainHold.Kept ->
                when (val chain = now.chain) {
                    is PeerChain.Copied -> if (chain.size() > 0) chain.copy(position, der, capacity) else refused(NO_CHAIN)
                    is PeerChain.Incomplete -> refused(rejectionOf(chain.gap))
                    is PeerChain.NotCopied -> refused(NO_CHAIN)
                }
            is ChainHold.Waiting, is ChainHold.LetGo -> refused(NO_CHAIN)
        }

    /** What the peer presented, for a check that judges it: none of it, a chain, or why there is no chain to judge. */
    fun presented(): Presented =
        when (val now = hold.load()) {
            is ChainHold.Kept ->
                when (val chain = now.chain) {
                    is PeerChain.Copied -> if (chain.size() > 0) Presented.Chain(chain.managedCopies()) else Presented.Nothing
                    is PeerChain.Incomplete -> Presented.Unjudgeable(rejectionOf(chain.gap))
                    is PeerChain.NotCopied -> Presented.Unjudgeable(NO_CHAIN)
                }
            is ChainHold.Waiting, is ChainHold.LetGo -> Presented.Unjudgeable(NO_CHAIN)
        }

    /** The connect is done with the chain: it is freed, now or when it arrives. */
    fun letGo() {
        when (val was = hold.exchange(ChainHold.LetGo)) {
            is ChainHold.Kept -> was.chain.free()
            is ChainHold.Waiting, is ChainHold.LetGo -> Unit
        }
    }

    private fun refused(rejection: PeerCertificateRejection): Nothing =
        raise(Raised.ChainRefused(rejection), QuicCloseCircumstance.HandshakeFailed)

    private fun rejectionOf(gap: ChainGap): PeerCertificateRejection =
        when (gap) {
            is ChainGap.TooLong -> PeerCertificateRejection.ChainTooLong(MAX_CHAIN_LENGTH)
            is ChainGap.TooLarge -> PeerCertificateRejection.CertificateTooLarge(gap.length.bytes, MAX_CERT_CAPACITY.bytes)
            is ChainGap.Unreadable -> NO_CHAIN
        }

    private companion object {
        val NO_CHAIN = PeerCertificateRejection.NoPeerCertificate
    }
}
