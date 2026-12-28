@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.test.Test
import kotlin.test.assertEquals

/** The address of a live peer of a lent server is made once, however the peers' hashes meet and however they alternate. */
class ReplyAddressesTests {
    private fun at(
        port: Int,
        ip: String = "127.0.0.1",
    ) = SocketAddress(IpAddress(ip), Port(port))

    private fun ReplyAddresses.answers(peer: SocketAddress) = assertEquals(peer, of(peer.toPeerKey()))

    @Test
    fun twoPeersInOneBucketHaveTheirAddressesMadeOnceEach() {
        val replies = ReplyAddresses(at(1), peers = 2)
        repeat(ROUNDS) {
            replies.answers(at(40_001))
            replies.answers(at(40_002))
        }
        assertEquals(2L, replies.made())
    }

    @Test
    fun threePeersThatShareABucketHaveTheirAddressesMadeOnceEach() {
        // Three peers 8 ports apart start their probes on one slot of the table's 8, answered in turn.
        val replies = ReplyAddresses(at(1), peers = 3)
        repeat(ROUNDS) { for (n in 0 until 3) replies.answers(at(40_000 + 8 * n)) }
        assertEquals(3L, replies.made(), "each address was made once, however many share a hash")
    }

    @Test
    fun aTableThatStartsOverStillAnswersEveryPeer() {
        val replies = ReplyAddresses(at(1), peers = 4)
        repeat(2) { for (n in 0 until 10) replies.answers(at(40_000 + n)) }
    }

    /** An IPv6 channel is asked for an IPv4 peer by the mapped address, whatever was heard from it and however long ago. */
    @Test
    fun anIpv4PeerOfAnIpv6ChannelIsNamedByItsMappedAddress() {
        val replies = ReplyAddresses(at(1, "::"), peers = 4)
        assertEquals(at(40_000, "::ffff:127.0.0.1"), replies.of(at(40_000).toPeerKey()))
    }

    private companion object {
        const val ROUNDS = 100
    }
}
