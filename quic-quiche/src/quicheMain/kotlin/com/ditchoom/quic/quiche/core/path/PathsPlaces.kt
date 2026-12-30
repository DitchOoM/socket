@file:Suppress("ktlint:standard:filename") // rule Q names the file path/Paths*: where a connection's paths stand is told from here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicPathUse
import com.ditchoom.quic.quiche.KnownPaths
import com.ditchoom.quic.quiche.PathPlace
import com.ditchoom.quic.quiche.QuicPathStats

/** `PathState::Validated`, as `quiche_path_stats.validation_state` reports it. */
internal const val QUICHE_PATH_VALIDATED = 3L

/** A server's paths: it may answer on each that is proven, and knows the network of none. */
internal object ServerPlaces : KnownPaths {
    override fun placeOf(path: QuicPathStats): PathPlace =
        PathPlace(
            when {
                path.active -> QuicPathUse.Carries
                path.validationState == QUICHE_PATH_VALIDATED -> QuicPathUse.Ready
                else -> QuicPathUse.Waits
            },
            NetworkId.Unidentified,
        )
}

/** What the client's move at [this] and [spare] make of quiche's [path], the socket that carries being on [network]; [works] is asked of the spare. */
internal fun Move.placeOf(
    path: QuicPathStats,
    network: NetworkId,
    spare: Spare,
    works: (PathEnd) -> Boolean,
): PathPlace {
    val at = path.local
    if (path.active) return PathPlace(QuicPathUse.Carries, networkOfActive(network))
    if (spare is Spare.Kept && spare.end.key == at) {
        return PathPlace(if (works(spare.end)) QuicPathUse.Ready else QuicPathUse.Waits, spare.toward.network)
    }
    return when (this) {
        is Move.Settled, is Move.Asked -> LEFT
        is Move.Probing -> asked(to.key, toward, at)
        is Move.Stranded -> asked(this.at.key, toward, at)
        is Move.Landing -> if (from.key == at) PathPlace(promotion.leaves(), network) else LEFT
    }
}

/** While a landing waits for the loop, the socket it calls the carrying one is still the one it leaves. */
private fun Move.networkOfActive(network: NetworkId): NetworkId =
    when (this) {
        is Move.Landing -> toward.network
        is Move.Settled, is Move.Asked, is Move.Probing, is Move.Stranded -> network
    }

private fun asked(
    under: PeerKey,
    toward: MoveWanted,
    at: PeerKey,
): PathPlace = if (under == at) PathPlace(QuicPathUse.Waits, toward.network) else LEFT

private fun Promotion.leaves(): QuicPathUse =
    when (this) {
        is Promotion.Asked.Keeping -> QuicPathUse.Ready
        is Promotion.Asked.Leaving, is Promotion.Validating -> QuicPathUse.Left
    }

/** Nobody knows any more which network the socket of a path that was left is on. */
private val LEFT = PathPlace(QuicPathUse.Left, NetworkId.Unidentified)
