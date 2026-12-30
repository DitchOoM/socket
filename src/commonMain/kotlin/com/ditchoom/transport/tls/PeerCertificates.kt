package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a connection's peer presented as its certificate: the answer of [Tls.Negotiated.takePeerCertificates]. */
sealed interface PeerCertificates {
    /** The platform does not say. */
    data object NotReported : PeerCertificates

    /** The peer sent no certificate. */
    data object Anonymous : PeerCertificates

    /** The peer's chain as DER, leaf first, each a read-only buffer the caller owns: free them when done (on native Linux they are native memory). */
    @Value
    class Presented(
        val chain: List<ReadBuffer>,
    ) : PeerCertificates {
        override fun toString(): String = "Presented(${chain.size} certificates)"
    }

    /** The peer presented a chain, and the connection has it no more: it was handed over before, or let go when the connection closed. */
    data object NoLongerHeld : PeerCertificates
}

/** A connection's hold of what its peer presented: a chain until it is taken or the connection closes, the other answers for good. */
@OptIn(ExperimentalAtomicApi::class)
@InternalSocketApi
class PeerCertificatesHeld private constructor(
    first: PeerCertificates,
) {
    private val now = AtomicReference(first)

    /** What the peer presented; a chain to the first who asks. */
    fun take(): PeerCertificates =
        when (val held = now.load()) {
            is PeerCertificates.Presented ->
                if (now.compareAndSet(held, PeerCertificates.NoLongerHeld)) held else PeerCertificates.NoLongerHeld
            PeerCertificates.Anonymous, PeerCertificates.NotReported, PeerCertificates.NoLongerHeld -> held
        }

    /** The connection is over: a chain nobody took goes back to its memory. Any thread; again does nothing. */
    fun letGo() {
        when (val left = take()) {
            is PeerCertificates.Presented -> left.chain.forEach { it.freeIfNeeded() }
            PeerCertificates.Anonymous, PeerCertificates.NotReported, PeerCertificates.NoLongerHeld -> Unit
        }
    }

    companion object {
        val NotReported = PeerCertificatesHeld(PeerCertificates.NotReported)
        private val Anonymous = PeerCertificatesHeld(PeerCertificates.Anonymous)

        /** The hold of [presented]; only a chain costs an object of its own. */
        fun of(presented: PeerCertificates): PeerCertificatesHeld =
            when (presented) {
                is PeerCertificates.Presented, PeerCertificates.NoLongerHeld -> PeerCertificatesHeld(presented)
                PeerCertificates.Anonymous -> Anonymous
                PeerCertificates.NotReported -> NotReported
            }
    }
}
