package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.address.Host
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.assumeWildcardRepliesLeaveFromArrival
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A server bound to the wildcard answers from the address each client sent to. The client here sends from 127.0.0.1
 * to another of the host's addresses, so the address the kernel would pick for a reply to 127.0.0.1 is not the one
 * the client's connected socket accepts; a peer on another machine meets the same choice whenever the server's host has
 * more than one address, as any IPv6 host with temporary addresses does. A stack whose wildcard replies leave from an
 * address the kernel picks skips it, loudly.
 */
class CoreWildcardReplySourceTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aClientThatSendsFromAnotherOfTheHostsAddressesCompletesAndEchoes() {
        assumeWildcardRepliesLeaveFromArrival(CoreWildcardReplySourceTests::class)
        recordedBlocking {
            val dialed = anotherLocalAddress()
            lateinit var served: CoreServer
            withCoreEchoServer(realClock, bind = wildcardV4()) { server ->
                served = server
                val client =
                    coreConnect(
                        host = Host(dialed),
                        port = server.port,
                        identity = Host("localhost"),
                        options = coreTestOptions,
                        factory = leakedMemory(),
                        api = platformQuicheApi(),
                        deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                        readPolicy = Deadline.Within(10.seconds),
                        writePolicy = Deadline.Within(10.seconds),
                        loops = loops,
                        routeSource = { RouteSource.Resolved(LOOPBACK) },
                    )
                try {
                    val payload = Random(1).nextBytes(1_024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                } finally {
                    client.connection.close(QuicError.NoError)
                }
                assertEquals(1L, server.counts.accepted)
            }
        }
    }
}

private const val LOOPBACK = "127.0.0.1"

/**
 * An IPv4 address of this host other than 127.0.0.1: 127.0.0.2 where it can be bound (every Linux host, a Mac with the
 * alias), else the first address of an interface that is up.
 */
private fun anotherLocalAddress(): String {
    val alias = "127.0.0.2"
    val aliased = runCatching { DatagramSocket(InetSocketAddress(alias, 0)).close() }.isSuccess
    if (aliased) return alias
    return NetworkInterface
        .getNetworkInterfaces()
        .asSequence()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .map { it.hostAddress }
        .first()
}
