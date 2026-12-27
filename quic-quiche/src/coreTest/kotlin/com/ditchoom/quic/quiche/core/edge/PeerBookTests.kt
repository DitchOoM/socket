@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertEquals

/** Live peers of a lent server's [PeerBook] are converted once each, however their hashes meet and however they alternate. */
class PeerBookTests {
    @Test
    fun twoPeersInOneBucketAreConvertedOnceEachInEitherDirection() =
        recordedBlocking {
            val book = PeerBook(UdpSocket.resolve(Host("127.0.0.1"), Port(1)).getOrElse { error("$it") }, peers = 2)
            val a = UdpSocket.resolve(Host("127.0.0.1"), Port(40_001)).getOrElse { error("$it") }
            val b = UdpSocket.resolve(Host("127.0.0.1"), Port(40_002)).getOrElse { error("$it") }
            repeat(ROUNDS) {
                assertEquals(a.toPathKey(), book.keyOf(a))
                assertEquals(b.toPathKey(), book.keyOf(b))
                assertEquals(a, book.addressOf(a.toPathKey()))
                assertEquals(b, book.addressOf(b.toPathKey()))
            }
            assertEquals(2L, book.conversions(), "each peer was converted once, on arrival, and its reply found it")
        }

    @Test
    fun threePeersThatShareABucketAreConvertedOnceEach() =
        recordedBlocking {
            // Three peers 8 ports apart start their probes on one slot of the book's 8, echoed in turn.
            val book = PeerBook(UdpSocket.resolve(Host("127.0.0.1"), Port(1)).getOrElse { error("$it") }, peers = 3)
            val peers = List(3) { UdpSocket.resolve(Host("127.0.0.1"), Port(40_000 + 8 * it)).getOrElse { error("$it") } }
            repeat(ROUNDS) {
                for (p in peers) {
                    assertEquals(p.toPathKey(), book.keyOf(p))
                    assertEquals(p, book.addressOf(p.toPathKey()))
                }
            }
            assertEquals(3L, book.conversions(), "each peer was converted once, however many share a hash")
        }

    @Test
    fun aBookThatStartsOverStillPairsEveryPeer() =
        recordedBlocking {
            val book = PeerBook(UdpSocket.resolve(Host("127.0.0.1"), Port(1)).getOrElse { error("$it") }, peers = 4)
            val peers = List(10) { UdpSocket.resolve(Host("127.0.0.1"), Port(40_000 + it)).getOrElse { error("$it") } }
            for (p in peers) assertEquals(p.toPathKey(), book.keyOf(p))
            // A forgotten peer's address is made again from its key: the same endpoint, not the same object.
            for (p in peers) {
                val made = book.addressOf(p.toPathKey())
                assertEquals(p.ip.toString() to p.port, made.ip.toString() to made.port)
                assertEquals(p.toPathKey(), book.keyOf(p))
            }
        }

    private companion object {
        const val ROUNDS = 100
    }
}
