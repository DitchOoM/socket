@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.testkit.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.ChannelClaim
import com.ditchoom.udp.ClaimSources
import com.ditchoom.udp.FirstBytes

/**
 * The first-byte claims of the RFC 7983 / RFC 9443 §3 table for the protocols whose modules live outside this repository, written
 * out by hand so a shared-port test can stand a port up with STUN, ZRTP, DTLS, TURN ChannelData and RTP/RTCP beside QUIC. Each
 * protocol's own module ships its claim next to its link (derived from its codec's dispatch where the first bytes identify it);
 * these are the reference the tests hold those against.
 *
 * ```
 *   0..3    STUN            80..127   QUIC (short header)        see QuicClaim
 *   4..15   unassigned     128..191   RTP/RTCP
 *  16..19   ZRTP           192..255   QUIC (long header)         see QuicClaim
 *  20..63   DTLS
 *  64..79   QUIC short header, or TURN ChannelData from a relay
 * ```
 */
object Rfc9443Claims {
    /** STUN (RFC 8489), ICE connectivity checks and TURN control messages: the first two bits are zero. */
    val Stun: ChannelClaim = ChannelClaim("STUN", FirstBytes.matching { it in 0..3 })

    /** ZRTP (RFC 6189) key agreement. */
    val Zrtp: ChannelClaim = ChannelClaim("ZRTP", FirstBytes.matching { it in 16..19 })

    /** DTLS (RFC 9147): content types 20 to 63. */
    val Dtls: ChannelClaim = ChannelClaim("DTLS", FirstBytes.matching { it in 20..63 })

    /** RTP/RTCP and SRTP/SRTCP (RFC 3550): version 2 in the top two bits. */
    val RtpRtcp: ChannelClaim = ChannelClaim("RTP/RTCP", FirstBytes.matching { (it shr 6) == 2 })

    /** TURN ChannelData (RFC 8656 §12): channel numbers 0x4000..0x4FFF, so first byte 64..79, only from the [relays] allocated on. */
    fun turnChannel(relays: Set<SocketAddress>): ChannelClaim =
        ChannelClaim("TURN ChannelData", FirstBytes.matching { it in 64..79 }, ClaimSources.Only(relays))
}
