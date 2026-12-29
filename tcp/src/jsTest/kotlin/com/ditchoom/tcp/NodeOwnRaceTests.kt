@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.AttemptResult
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.ConnectSummary
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val ownRaceNet: dynamic = js("require('net')")

/**
 * Node connects by our own race (`connectRace` with the config's pacing) and never by Node's: a name is resolved here
 * (`dns.lookup(host, { all: true, verbatim: true })`, as net.js does for autoSelectFamily; net.js:1186-1190,1800-1805 at v26.2.0),
 * and every attempt dials one literal address with `autoSelectFamily: false`. Loopback only.
 */
class NodeOwnRaceTests {
    private class Seen {
        val events = Channel<Any>(Channel.UNLIMITED)
        val observer = Observer { events.trySend(it) }

        suspend fun summary(): ConnectSummary {
            while (true) {
                val e = withTimeout(10.seconds) { events.receive() }
                if (e is ConnectSummary) return e
            }
        }
    }

    private fun attempts(summary: ConnectSummary) = summary.timing.phases.filterIsInstance<ConnectPhase.Attempt>()

    /** A plain server on [host], or null where the host has no such loopback. */
    private suspend fun listening(host: String): Pair<dynamic, Int>? {
        val up = CompletableDeferred<Boolean>()
        val server: dynamic = ownRaceNet.createServer { s: dynamic -> s.on("error") { _: dynamic -> } }
        server.on("error") { _: dynamic -> up.complete(false) }
        server.listen(0, host) { up.complete(true) }
        if (!up.await()) return null
        return Pair(server, (server.address().port as Number).toInt())
    }

    private val config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds)

    @Test
    fun aNameWhoseFirstAddressRefusesIsWonOnTheSecondAndTheFirstIsRecorded() =
        runTestNoTimeSkipping {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val (server, port) = listening("127.0.0.1") ?: fail("no IPv4 loopback")
            try {
                val seen = Seen()
                val via =
                    config.withNameResolution(
                        NameResolution.Via { Resolution.Resolved(listOf(IpAddress("::1"), IpAddress("127.0.0.1"))) },
                    )
                connectTcp(Dial("two.test", port), via.observe(AllLayers.Info, seen.observer)) { }
                    .fold({ }, { fail("not connected: $it") })
                val tried = attempts(seen.summary())
                assertEquals(listOf(IpAddress("::1"), IpAddress("127.0.0.1")), tried.map { it.address })
                val lost = assertIs<AttemptResult.Lost>(tried[0].result)
                assertIs<TransportFailure.Connect.Refused>(assertIs<Unreachable>(lost.failure).why)
                assertEquals(AttemptResult.Won, tried[1].result)
            } finally {
                server.close { }
            }
        }

    @Test
    fun aPlatformNameIsRacedByUsInResolverOrder() =
        runTestNoTimeSkipping {
            if (!isNodeJs) return@runTestNoTimeSkipping
            // localhost is loopback without a query, IPv4 first (RFC 6761 6.3, RFC 8305 4); the server is on IPv6 only.
            val (server, port) = listening("::1") ?: return@runTestNoTimeSkipping
            try {
                val seen = Seen()
                connectTcp(Dial("localhost", port), config.observe(AllLayers.Info, seen.observer)) { }
                    .fold({ }, { fail("not connected: $it") })
                val tried = attempts(seen.summary())
                assertEquals(listOf(IpAddress("127.0.0.1"), IpAddress("::1")), tried.map { it.address })
                assertIs<AttemptResult.Lost>(tried[0].result)
                assertEquals(AttemptResult.Won, tried[1].result)
            } finally {
                server.close { }
            }
        }

    @Test
    fun refusedOnEveryAddressIsRefusedNotAnAggregate() =
        runTestNoTimeSkipping {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val (server, port) = listening("127.0.0.1") ?: fail("no IPv4 loopback")
            server.close { }
            val seen = Seen()
            val why =
                connectTcp(Dial("localhost", port), config.observe(AllLayers.Info, seen.observer)) { }
                    .fold({ fail("connected to a closed port") }, { it })
            assertIs<TransportFailure.Connect.Refused>(assertIs<Unreachable>(why).why)
            val summary = assertIs<ConnectFailed>(seen.summary())
            assertTrue(attempts(summary).all { (it.result as? AttemptResult.Lost)?.failure is Unreachable }, "every attempt is typed")
        }

    @Test
    fun anUnknownNameIsTheTypedResolutionFailure() =
        runTestNoTimeSkipping {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val why = dialFailure("this.host.does.not.exist.invalid", 80, config)
            val unknown = assertIs<TransportFailure.UnknownHost>(assertIs<Unreachable>(why).why)
            // ENOTFOUND is no address, and not why; EAI_AGAIN (the resolver not answering) is the sandbox's, and is typed too.
            if (unknown is TransportFailure.UnknownHost.ResolveFailed) {
                assertTrue(unknown.why == ResolveFailure.Unexplained || unknown.why == ResolveFailure.TimedOut, "${unknown.why}")
            }
        }

    @Test
    fun tlsToLocalhostChecksTheCertificateAgainstTheNameNotTheAddress() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls13)
            try {
                val trust = NodeTrust { arrayOf(AlpnTestCertificate.CERT_PEM) }
                val connection =
                    NodeTcpConnection(
                        TcpConfig.client(config, tls = TlsConfig.Default),
                        NetworkBinding.DefaultRoute,
                        trust,
                    )
                try {
                    connection.open(Dial("localhost", server.port))
                    assertIs<Tls.Negotiated>(connection.tls)
                } finally {
                    connection.close()
                }
            } finally {
                server.close()
            }
        }
}
