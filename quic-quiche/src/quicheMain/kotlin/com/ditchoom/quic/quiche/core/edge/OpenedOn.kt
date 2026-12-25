package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkId
import com.ditchoom.network.networkId
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.udp.sameNetwork
import com.ditchoom.quic.quiche.hostLiteral

/**
 * What a connect knows of the network its socket was opened on. Only [openedOn] makes a [Known] one: a network the platform named at some
 * moment is no more than a guess, and stays [Unknown].
 */
internal sealed interface OpenedOn {
    /** The socket is on [network]. */
    sealed class Known(
        val network: NetworkId,
    ) : OpenedOn

    /**
     * The platform named no network, or its networks changed while the socket was opened and its address does not say which one it is on. The
     * feed finds out: the socket is the named network's if the route leaves from its address, and moves otherwise.
     */
    data object Unknown : OpenedOn

    /** The socket is on no network: its peer is this host, which it reaches whatever the networks do ([PeerReach.ThisHost]). */
    data object ThisHost : OpenedOn
}

/** Whether what a connection sends to its peer leaves this host. */
internal enum class PeerReach {
    /** The peer is a loopback address: no network holds it, so no change of networks is a change for the connection. */
    ThisHost,

    /** The peer is reached over whichever network the route to it leaves on. */
    OverANetwork,
}

/** Where [peer] is, by its address alone. */
internal fun reachOf(peer: PathKey): PeerReach = if (peer.unmapped().isLoopback()) PeerReach.ThisHost else PeerReach.OverANetwork

/** The socket is pinned to it. */
private class ByPin(
    network: NetworkId,
) : OpenedOn.Known(network)

/** One network had the socket's address after it was opened, and no other one had it before. */
private class ByAddress(
    network: NetworkId,
) : OpenedOn.Known(network)

/**
 * The platform named it before the socket was opened, said nothing until after, and nothing it says of addresses speaks against it. A name
 * that went and came back in between is a guess: the socket may have been opened on the network between.
 */
private class ByName(
    network: NetworkId,
) : OpenedOn.Known(network)

/**
 * What is known of the network a connect's socket, bound to [local] with its peer as far as [reach] says, was opened on between what the
 * platform had said [before] and [after].
 */
internal fun openedOn(
    reach: PeerReach,
    pin: FirstPin,
    before: Heard,
    after: Heard,
    local: PathKey,
): OpenedOn =
    when (pin) {
        is FirstPin.Radio -> ByPin(pin.pin.id)
        is FirstPin.Default ->
            when (reach) {
                PeerReach.ThisHost -> OpenedOn.ThisHost
                PeerReach.OverANetwork -> openedOnDefault(before, after, local.hostLiteral())
            }
    }

private fun openedOnDefault(
    before: Heard,
    after: Heard,
    host: String,
): OpenedOn {
    val holders = after.reading.links.holdersOf(host)
    val holder = holders.singleOrNull()
    if (holder != null &&
        before.reading.links
            .holdersOf(host)
            .all { it.sameNetwork(holder) }
    ) {
        return ByAddress(holder)
    }
    val named = after.reading.state.networkId
    val stood = after.observations == before.observations && named.sameNetwork(before.reading.state.networkId)
    return when {
        !stood || named == NetworkId.Unidentified -> OpenedOn.Unknown
        holders.isEmpty() || holders.any { it.sameNetwork(named) } -> ByName(named)
        else -> OpenedOn.Unknown
    }
}

/** The network the loop holds the socket on until its feed says more. */
internal fun OpenedOn.networkOrNone(): NetworkId =
    when (this) {
        is OpenedOn.Known -> network
        is OpenedOn.Unknown, is OpenedOn.ThisHost -> NetworkId.Unidentified
    }
