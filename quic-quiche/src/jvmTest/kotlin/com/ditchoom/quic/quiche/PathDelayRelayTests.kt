package com.ditchoom.quic.quiche

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class PathDelayRelayTests {
    /** What the relay sent toward a client is counted by that client's port and the instant it left, so a test can say what was in flight after a moment. */
    @Test
    fun theRelayCountsWhatItSentTowardAClientFromAMomentOn() {
        // The instants datagrams are stamped with are the test's own: each round has its own, so what was sent "since" one is exact.
        val now =
            java.util.concurrent.atomic
                .AtomicLong()
        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { upstream ->
            PathDelayRelay(InetSocketAddress("127.0.0.1", upstream.localPort), 5.milliseconds, sentAt = { now.get() }).use { relay ->
                DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { client ->
                    client.soTimeout = RECEIVE_BUDGET_MILLIS
                    val ping = DatagramPacket(ByteArray(1), 1, InetSocketAddress("127.0.0.1", relay.port))
                    val heard = DatagramPacket(ByteArray(8), 8)
                    repeat(2) { round ->
                        val before = now.addAndGet(1_000L)
                        client.send(ping)
                        upstream.soTimeout = RECEIVE_BUDGET_MILLIS
                        upstream.receive(heard)
                        upstream.send(DatagramPacket(ByteArray(1), 1, heard.socketAddress))
                        client.receive(heard)
                        assertEquals(round + 1, relay.sentTo(client.localPort, 0L), "everything sent to the client so far")
                        assertEquals(1, relay.sentTo(client.localPort, before), "what was sent to the client since round $round began")
                    }
                    assertEquals(0, relay.sentTo(client.localPort, now.get() + 1), "nothing was sent after now")
                    assertEquals(listOf(client.localPort), relay.clientPorts())
                }
            }
        }
    }

    private companion object {
        const val RECEIVE_BUDGET_MILLIS = 5_000
    }
}
