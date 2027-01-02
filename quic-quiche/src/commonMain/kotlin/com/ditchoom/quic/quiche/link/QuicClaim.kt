@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.link

import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.udp.ClaimSources
import com.ditchoom.udp.Cover
import com.ditchoom.udp.DatagramClaim
import com.ditchoom.udp.FirstBytes

/**
 * QUIC's claim on a shared UDP port (RFC 9443): the first bytes QUIC can start a datagram with, and the one place that is not
 * the first byte alone.
 *
 * ```
 * udp.share(scope) {
 *     val quic = claim(QuicClaim)
 *     unclaimed(Unclaimed.Drop)
 *     quic
 * }
 * ```
 *
 * **Bytes.** A QUIC packet sets the fixed bit (0x40) in its first byte whether its header is long or short: 64..127 (short
 * header, form bit 0) and 192..255 (long header, form bit 1). 128..191 is RTP/RTCP (version 2 in the top two bits); QUIC never
 * sets the fixed bit to 0 here because this endpoint does not advertise `grease_quic_bit` on a shared socket (RFC 9287 and RFC 9443
 * §3: a peer allowed to grease would send short headers that land in the STUN and DTLS ranges).
 *
 * **The refinement.** TURN ChannelData starts with the channel number's high byte, 0x40..0x4F, which is 64..79: inside QUIC's
 * short-header range. The bytes cannot tell them apart; RFC 9443 settles it by source, because ChannelData only comes from a
 * relay we allocated on. [QuicClaim] on a port that never relays owns 64..79 outright. On a port that relays, use
 * [besideTurn] with the relays' addresses: QUIC then yields 64..79 from those sources (and only there: QUIC from a relay's address in every other byte is still QUIC), and TURN's claim (`Only` the same
 * relays) takes them. The overlap check at open accepts the pair because no sender is in both, and refuses a pair whose relay
 * sets differ in a way that leaves a sender claimed twice.
 */
object QuicClaim : DatagramClaim<AnyPeerDatagramChannel> {
    override val name: String = "QUIC"

    override val covers: List<Cover> = listOf(Cover(FirstBytes.matching { it in 64..127 } + FirstBytes.matching { it in 192..255 }))

    override fun handle(lane: AnyPeerDatagramChannel): AnyPeerDatagramChannel = lane

    /**
     * QUIC on a port that also relays through TURN: the same bytes, from every sender but [relays]. The relays' datagrams in
     * 64..79 are TURN ChannelData, claimed by the TURN stack's own claim over `ClaimSources.Only(relays)`.
     */
    fun besideTurn(relays: Set<SocketAddress>): DatagramClaim<AnyPeerDatagramChannel> = QuicClaimBesideTurn(relays)
}

/** [QuicClaim] that yields 64..79 from [relays] (TURN servers this endpoint has an allocation on) to TURN. */
@Value
private class QuicClaimBesideTurn(
    private val relays: Set<SocketAddress>,
) : DatagramClaim<AnyPeerDatagramChannel> {
    override val name: String get() = QuicClaim.name

    override val covers: List<Cover> =
        listOf(
            Cover(FirstBytes.matching { it in 80..127 } + FirstBytes.matching { it in 192..255 }),
            Cover(FirstBytes.matching { it in 64..79 }, ClaimSources.AnyExcept(relays)),
        )

    override fun handle(lane: AnyPeerDatagramChannel): AnyPeerDatagramChannel = lane
}
