@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.outcome.Handle
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel

/**
 * What one protocol says about a datagram port it shares: which first bytes are its own ([bytes], and from which senders:
 * [sources]) and what its stack is handed ([H], a typed handle). `udp` has no list of protocols; every protocol ships its own
 * claim beside its link, [share] checks at open that no two claims want the same datagram, and routes by a 256-entry table.
 *
 * A claim is derived from the protocol's codec wherever the protocol has identifying first bytes (the codec's dispatch table is
 * the set); it is written by hand only where the identity is not a first-byte set alone, as QUIC's is not (see
 * `com.ditchoom.quic.quiche.link.QuicClaim`, which yields 64..79 to TURN ChannelData by source).
 *
 * ```kotlin skip="the claims are of the protocols that share the port"
 * udp.share(scope) {
 *     val quic = claim(QuicClaim)
 *     val stun = claim(StunClaim)
 *     unclaimed(Unclaimed.Drop)
 *     quic to stun
 * }
 * ```
 *
 * A protocol author or a test kit on top of this library implements this interface (every protocol ships its own claim beside its link), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalDatagramApi
interface DatagramClaim<out H> {
    /** The name failures and drop counts carry: the protocol, as a person would say it. */
    val name: String

    /**
     * What this claim covers: first bytes, each with the senders it covers them from. Nearly every claim is one [Cover]; QUIC's
     * is two, because it owns 64..79 only from senders that are not TURN relays.
     */
    val covers: List<Cover>

    /**
     * Makes the stack's handle over [lane]: the port's routed datagrams for this claim and its sends. Most claims answer [lane]
     * itself (a [Datagrams.AnyPeer][com.ditchoom.io.datagram.Datagrams.AnyPeer]); a claim that wraps it keeps the receive
     * and send semantics: a send never waits, a receive lends the datagram to a block.
     */
    fun handle(lane: AnyPeerDatagramChannel): H
}

/** First bytes and the senders they are covered from: one part of a [DatagramClaim]. */
@Value
@ExperimentalDatagramApi
class Cover(
    val bytes: FirstBytes,
    val sources: ClaimSources = ClaimSources.Anyone,
)

/**
 * A claim whose handle is the routed channel itself: the common case, and the whole of a claim derived from a codec's dispatch.
 */
@Value
@ExperimentalDatagramApi
class ChannelClaim(
    override val name: String,
    override val covers: List<Cover>,
) : DatagramClaim<AnyPeerDatagramChannel> {
    /** A claim over [bytes] from [sources]: one cover. */
    constructor(
        name: String,
        bytes: FirstBytes,
        sources: ClaimSources = ClaimSources.Anyone,
    ) : this(name, listOf(Cover(bytes, sources)))

    override fun handle(lane: AnyPeerDatagramChannel): AnyPeerDatagramChannel = lane
}

/** What [share] does with a datagram no claim covers: the first byte is in no claim, the sender is in none, or there is no first byte. */
@ExperimentalDatagramApi
sealed interface Unclaimed {
    /** Drops it and counts it ([SharedDropCounts.unclaimed]). The default: a datagram on a shared port that nobody owns is junk or a scan. */
    data object Drop : Unclaimed

    /**
     * Hands it to [handler], on the port's one reader, lent for the call: copy what must outlive it. A handler that throws ends
     * the port (every handle then answers closed), so it does not throw. It does not wait: while it runs, no claim is routed.
     */
    @Handle
    class Deliver(
        val handler: UnclaimedHandler,
    ) : Unclaimed
}

/** What an [Unclaimed.Deliver] runs on each unclaimed datagram. */
@ExperimentalDatagramApi
fun interface UnclaimedHandler {
    fun handle(datagram: ReceivedDatagram)
}
