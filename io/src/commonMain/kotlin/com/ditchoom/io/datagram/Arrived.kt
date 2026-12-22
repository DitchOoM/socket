package com.ditchoom.io.datagram

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi

/**
 * One datagram, lent for one [DatagramMachine.onDatagram] call. A host (or a layer that passes datagrams up) owns one instance and fills it
 * again for each datagram, so a datagram costs no object.
 *
 * Two pairs of names:
 * - [from] and [on]: who sent it and which local end it came to, at this layer. A layer may rename them for the layer above ([relay]): ICE
 *   gives DTLS two fixed names.
 * - [wireFrom] and [wireOn]: the address on the wire and the end the host hosts the link under. Only the host sets them, and [relay] copies
 *   them, so every layer can refuse a stranger by the real address. Neither is ever [PeerKey.Unknown].
 *
 * [payload] is the host's block, windowed. Read forward from its position to its limit: the first byte is at `position()`, not at index 0.
 * Do not move the position below where it was lent, raise the limit, write, or keep it after the call: keeping the bytes means copying them.
 */
@InternalIoApi
class Arrived {
    var from: PeerKey = PeerKey.Unknown
        private set
    var on: PeerKey = PeerKey.Unknown
        private set
    var wireFrom: PeerKey = PeerKey.Unknown
        private set
    var wireOn: PeerKey = PeerKey.Unknown
        private set

    /** The multicast group it was sent to, or [PeerKey.Unknown] for one sent to this host, or where the link does not tell ([LinkTells.Group]). */
    var group: PeerKey = PeerKey.Unknown
        private set

    /** The interface it arrived on, where the link tells ([LinkTells.ArrivalInterface]). */
    var via: Via = Via.Unknown
        private set
    var mark: Ecn = Ecn.Unknown
        private set
    var hopLimit: HopLimit = HopLimit.Unknown
        private set
    lateinit var payload: ReadBuffer
        private set

    /** The host's side: a datagram of [payload] from [wireFrom] that came to [on], on the link hosted under [wireOn]. */
    fun lend(
        wireFrom: PeerKey,
        wireOn: PeerKey,
        on: PeerKey,
        group: PeerKey,
        via: Via,
        mark: Ecn,
        hopLimit: HopLimit,
        payload: ReadBuffer,
    ) {
        this.from = wireFrom
        this.on = on
        this.wireFrom = wireFrom
        this.wireOn = wireOn
        this.group = group
        this.via = via
        this.mark = mark
        this.hopLimit = hopLimit
        this.payload = payload
    }

    /** A layer's side: this is [below] as the layer above sees it, [from] and [on] by the names it knows. Every other fact is [below]'s. */
    fun relay(
        below: Arrived,
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
    ) {
        this.from = from
        this.on = on
        this.wireFrom = below.wireFrom
        this.wireOn = below.wireOn
        this.group = below.group
        this.via = below.via
        this.mark = below.mark
        this.hopLimit = below.hopLimit
        this.payload = payload
    }
}
