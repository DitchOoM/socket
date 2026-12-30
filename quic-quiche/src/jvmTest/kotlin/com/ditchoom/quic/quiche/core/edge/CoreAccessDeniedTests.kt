@file:OptIn(com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.QuicAccessDenial
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicSendRefusal
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.UnresolvedRouteSourceException
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.PermissionRead
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.AttachedPrefix
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpConnectException
import java.net.NoRouteToHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connect the system refuses as it refuses an app the local network fails at once, naming the access and its remedy;
 * one it refuses for any other reason fails as it did before. Documentation addresses: nothing leaves the host.
 */
class CoreAccessDeniedTests {
    private class RefusesEverySend(
        private val real: EndpointLinks,
        private val why: DatagramRefusal,
    ) : EndpointLinks by real {
        override fun send(batch: SendBatch): BatchSent = BatchSent.UpTo(0, why)
    }

    private val docNet = { listOf(AttachedPrefix(PeerKey.v4(0, 0xC000_0200L), 24)) } // 192.0.2.0/24
    private val noRoute: suspend (UdpSocketChannelFactory) -> RouteSource = {
        RouteSource.Unresolved(
            RouteProbeFailure.ProbeRefused(
                UdpConnectException(UdpConnectError.Unreachable(ERRNO_NOT_SURFACED), NoRouteToHostException("No route to host")),
            ),
        )
    }

    private suspend fun connect(
        host: String,
        access: AccessGuard,
        wrapIo: (EndpointLinks) -> EndpointLinks = { it },
        routeSource: suspend (UdpSocketChannelFactory) -> RouteSource = { it.routeSourceAddress() },
    ): CoreClient =
        coreConnect(
            host = Host(host),
            port = 4433,
            identity = Host("localhost"),
            options = coreTestOptions.withHandshakePolicy(HandshakePolicy.Bounded(BOUND)),
            factory = BufferFactory.Default,
            api = loadQuicheApi(),
            deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
            readPolicy = Deadline.Within(10.seconds),
            writePolicy = Deadline.Within(10.seconds),
            wrapIo = wrapIo,
            routeSource = routeSource,
            flight = TEST_FLIGHT,
            access = access,
            loops = realClock.loops,
        )

    /** The connect's failure and how long it took. */
    private suspend fun failure(connect: suspend () -> CoreClient): Pair<Throwable, Duration> {
        val began = TimeSource.Monotonic.markNow()
        try {
            connect()
        } catch (failed: Exception) {
            return failed to began.elapsedNow()
        }
        error("the connect cannot complete when nothing is sent")
    }

    private fun quiche(test: suspend () -> Unit) = recordedBlocking { skipOnMissingNativeLib(CoreAccessDeniedTests::class) { test() } }

    @Test
    fun androidWithThePermissionWithheldFailsAtOnceNamingThePermission() =
        quiche {
            val guard = AccessGuard.AndroidPermission({ PermissionRead.Withheld }, docNet)
            val (thrown, _) =
                failure { connect("192.0.2.10", guard, wrapIo = { RefusesEverySend(it, DatagramRefusal.PeerRefusal.NotPermitted) }) }

            // No time asserted: a denial that waited out the handshake bound would end as HandshakeSend, not AccessDenied, on any machine.
            val closed = assertIs<QuicCloseException>(thrown)
            val end = assertIs<QuicConnectionEnd.Refused.BySystem.NoPermission>(closed.end)
            assertSame(QuicAccessDenial.AndroidPermissionNotHeld, end.denial)
            assertEquals(NetworkAccess.LocalNetwork, end.denial.access)
            assertTrue("ACCESS_LOCAL_NETWORK" in closed.message.orEmpty(), "message was: ${closed.message}")
        }

    /** Data Saver, a background firewall chain or VPN lockdown refuses sends as not permitted too: not the permission. */
    @Test
    fun androidWithThePermissionWithheldDoesNotBlameItForLoopbackOrInternetPeers() =
        quiche {
            val guard = AccessGuard.AndroidPermission({ PermissionRead.Withheld }, docNet)
            for (host in listOf("127.0.0.1", "203.0.113.10")) {
                val (thrown, took) =
                    failure { connect(host, guard, wrapIo = { RefusesEverySend(it, DatagramRefusal.PeerRefusal.NotPermitted) }) }

                val end = assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(assertIs<QuicCloseException>(thrown).end, host)
                assertEquals(QuicSendRefusal.PermissionDenied, end.refusal, host)
                assertTrue(took >= BOUND, "$host ended after $took, before the bound")
            }
        }

    @Test
    fun macosNoRouteOnTheRouteProbeToAnOnLinkPeerFailsAtOnceAsLikelyLocalNetworkPrivacy() =
        quiche {
            val (thrown, took) = failure { connect("192.0.2.10", AccessGuard.MacosPrivacy(docNet), routeSource = noRoute) }

            val closed = assertIs<QuicCloseException>(thrown)
            val end = assertIs<QuicConnectionEnd.Refused.BySystem.NoPermission>(closed.end)
            assertIs<QuicAccessDenial.Likely>(end.denial)
            assertSame(QuicAccessDenial.MacosNoRouteOnLink, end.denial)
            assertTrue("Local Network" in closed.message.orEmpty(), "message was: ${closed.message}")
        }

    @Test
    fun macosNoRouteToAPeerOffTheLinkStaysAnUnresolvedRoute() =
        quiche {
            val (thrown, _) = failure { connect("203.0.113.10", AccessGuard.MacosPrivacy(docNet), routeSource = noRoute) }

            assertIs<UnresolvedRouteSourceException>(thrown)
        }

    @Test
    fun macosNoRouteOnALaterRouteProbeToTheSamePeerStaysAnUnresolvedRoute() =
        quiche {
            val guard = AccessGuard.MacosPrivacy(docNet)
            failure { connect("192.0.2.11", guard, routeSource = noRoute) }

            val (thrown, _) = failure { connect("192.0.2.11", guard, routeSource = noRoute) }

            assertIs<UnresolvedRouteSourceException>(thrown, "a reconnect may follow a neighbour that stopped answering")
        }

    /**
     * After a neighbour stops answering, macOS refuses the first send of a new socket to it at once, for about twenty
     * seconds: a dead host on the link looks like the privacy refusal, so no refused send is judged on macOS.
     */
    @Test
    fun macosEverySendToAnOnLinkPeerRefusedWithNoRouteWaitsOutTheBound() =
        quiche {
            val (thrown, took) =
                failure {
                    connect(
                        "192.0.2.10",
                        AccessGuard.MacosPrivacy(docNet),
                        wrapIo = { RefusesEverySend(it, DatagramRefusal.PeerRefusal.Unreachable.Host) },
                    )
                }

            val end = assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(assertIs<QuicCloseException>(thrown).end)
            assertEquals(QuicSendRefusal.HostUnreachable, end.refusal)
            assertTrue(took >= BOUND, "ended after $took, before the bound")
        }

    @Test
    fun macosEverySendToAPeerOffTheLinkRefusedWithNoRouteStillWaitsOutTheBound() =
        quiche {
            val (thrown, took) =
                failure {
                    connect(
                        "203.0.113.10",
                        AccessGuard.MacosPrivacy(docNet),
                        wrapIo = { RefusesEverySend(it, DatagramRefusal.PeerRefusal.Unreachable.Host) },
                    )
                }

            val end = assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(assertIs<QuicCloseException>(thrown).end)
            assertEquals(QuicSendRefusal.HostUnreachable, end.refusal)
            assertTrue(took >= BOUND, "ended after $took, before the bound")
        }

    @Test
    fun theProbeRefusalOfAnUnguardedPlatformStaysAnUnresolvedRoute() =
        quiche {
            val (thrown, _) = failure { connect("192.0.2.10", AccessGuard.Unguarded, routeSource = noRoute) }

            assertIs<UnresolvedRouteSourceException>(thrown)
        }

    private companion object {
        val BOUND = 2.seconds
    }
}
