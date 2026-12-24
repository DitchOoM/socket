@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * One end told for every connection a TCP or TLS server told as accepted, over every way the connection ends: its handler
 * returns, its handler throws, its peer closes first, the server stops while the handler waits. A connection counted as live
 * from its accept to its end must not stay live: a count of accepted minus ended that rises for ever hides a leak.
 */
class TcpEndingsLedgerTests {
    private enum class Ending {
        HandlerReturns,
        HandlerThrows,
        PeerClosesFirst,
        ServerStopsWhileHandlerWaits,
    }

    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    /** The server's accept and end are told by the library's own listener, which the simulated network runs as the system's does. */
    @Test
    fun everyEndingOfATcpConnectionIsToldOnceForEachAccept() =
        runTest {
            for (ending in Ending.entries) ledger(ending, tls = false, net = FakeNetwork(this))
        }

    @Test
    fun everyEndingOfATlsConnectionIsToldOnceForEachAccept() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            for (ending in Ending.entries) ledger(ending, tls = true, net = null)
        }

    private suspend fun CoroutineScope.ledger(
        ending: Ending,
        tls: Boolean,
        net: FakeNetwork?,
    ) {
        val events = ServerEvents()
        val observed = TransportConfig.Default.leaked().observe(Tcp.Info, events.observer)
        val config = net?.config(observed) ?: observed
        val bound =
            if (net != null) {
                net.bindLoopback(0, config)
            } else {
                TcpListener.bindLoopback(0, config, tls = if (tls) testServerTls() else ServerTls.Plaintext)
            }
        val server =
            bound.fold({ it }, { why ->
                // A platform that cannot terminate TLS on a server is skipped for TLS, as the other TLS server tests are.
                if (tls) return
                fail("not bound: $why")
            })
        val handling = CompletableDeferred<Unit>()
        val clients = ClientsHold()
        val serving =
            launch(if (net != null) EmptyCoroutineContext else Dispatchers.Default) {
                server.serve {
                    handling.complete(Unit)
                    when (ending) {
                        Ending.HandlerReturns -> Unit
                        Ending.HandlerThrows -> {
                            clients.awaitAClient()
                            error("handler bug")
                        }
                        Ending.PeerClosesFirst, Ending.ServerStopsWhileHandlerWaits -> {
                            var chunk = readCopyOrNull(Deadline.Within(30.seconds))
                            while (chunk != null) {
                                chunk.freeIfNeeded()
                                chunk = readCopyOrNull(Deadline.Within(30.seconds))
                            }
                        }
                    }
                }
            }
        try {
            val client = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
            val handler: suspend TcpConnection.() -> Unit = {
                clients.holds()
                withTimeout(10.seconds) { handling.await() }
                if (ending == Ending.ServerStopsWhileHandlerWaits) serving.cancelAndJoin()
            }
            if (net != null) {
                net.connectTcp(Dial(FAKE_SERVER, server.port), net.config(client), block = handler)
            } else {
                val clientTls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext
                connectTcp(Dial("127.0.0.1", server.port), client, tls = clientTls, block = handler)
            }.orReturn { fail("$ending tls=$tls: no connection: $it") }
            val seen = ArrayList<Observed>()
            withTimeout(10.seconds) {
                while (seen.count { it is Ended } < 1) seen += events.channel.receive()
            }
            assertEquals(1, seen.count { it is Accepted }, "$ending tls=$tls: one accept: $seen")
            assertEquals(1, seen.count { it is Ended }, "$ending tls=$tls: one end: $seen")
            assertTrue(
                seen.indexOfFirst { it is Accepted } < seen.indexOfFirst { it is Ended },
                "$ending tls=$tls: accept before end: $seen",
            )
        } finally {
            serving.cancelAndJoin()
            server.stopAccepting()
        }
    }
}
