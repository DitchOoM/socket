@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Zone
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.toSocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi

/**
 * The addresses a lent server sends to, each made once from its [PeerKey]: a lent channel is asked by address, and quiche names a peer by
 * its key. An open-addressed table of up to [peers] peers whatever their hashes: a lookup probes from the hash's slot to the peer or to a
 * free slot, and no peer displaces another. A full table starts over empty, so a live peer's address is made once more after every
 * [peers] new ones. The loop thread only.
 */
@LoopOnly
internal class ReplyAddresses(
    /** The address the channel is bound to, whose form (an IPv6 channel names an IPv4 peer by its mapped address) the replies take. */
    private val local: SocketAddress,
    private val peers: Int = PEERS,
) {
    private val mask = slotsFor(peers) - 1
    private val keys = Array(mask + 1) { PeerKey.Unknown }
    private val addresses = Array(mask + 1) { local }
    private var held = 0
    private var made = 0L

    fun of(peer: PeerKey): SocketAddress {
        val at = seek(peer)
        if (keys[at] == peer) return addresses[at]
        made++
        val address = peer.toSocketAddress().onChannelAt(local)
        if (held == peers) {
            keys.fill(PeerKey.Unknown)
            addresses.fill(local)
            held = 0
        }
        val free = seek(peer)
        keys[free] = peer
        addresses[free] = address
        held++
        return address
    }

    /** Tests: the addresses made so far, each one a new peer's or one forgotten when the table started over. */
    fun made(): Long = made

    /** The slot [peer] is in, or the free one it would take. */
    private fun seek(peer: PeerKey): Int {
        val hash = peer.hashCode()
        var at = (hash xor (hash ushr HASH_SPREAD)) and mask
        while (keys[at].family != PeerFamily.Unknown && keys[at] != peer) at = (at + 1) and mask
        return at
    }

    private companion object {
        /** Peers the table holds before it starts over. */
        const val PEERS = 256
        const val HASH_SPREAD = 16

        /** The power of two above twice [peers], so the table is at most half full and every probe meets a free slot. */
        fun slotsFor(peers: Int): Int = (maxOf(peers, 1) * 2 - 1).takeHighestOneBit() shl 1
    }
}

/** Who sent slot [index]'s datagram, from the address a channel gives: its bits, so no object is made. */
internal fun ReceiveRecords.cameFrom(
    index: Int,
    address: SocketAddress,
) = when (val ip = address.ip) {
    is IpAddress.V4 -> from(index, PeerFamily.V4, address.port.number, 0L, ip.bits.toLong() and V4_MASK, 0)
    is IpAddress.V6 ->
        if (ip.hi == 0L && ip.lo ushr Int.SIZE_BITS == V4_MAPPED) {
            from(index, PeerFamily.V4, address.port.number, 0L, ip.lo and V4_MASK, 0)
        } else {
            from(index, PeerFamily.V6, address.port.number, ip.hi, ip.lo, scopeOf(ip.zone))
        }
}

private fun scopeOf(zone: Zone): Int =
    when (zone) {
        is Zone.Index -> zone.index.value.toInt()
        Zone.None, is Zone.Named -> 0
    }

private const val V4_MASK = 0xFFFFFFFFL
private const val V4_MAPPED = 0xFFFFL
