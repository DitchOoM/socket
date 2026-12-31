package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * An endpoint's ledgers count what that endpoint made, and only that: a connect run under its own [Ledgers] has its socket and
 * its connection in them while it is up, nothing of another endpoint is, and both are back at zero once it closed. This is
 * what makes "my ledger is zero" in the leak tests mean something: the count is not vacuously zero because it was never
 * wired, and not unreachable because another test's leftover sits in it.
 */
class EndpointLedgersTests {
    @Test
    fun aConnectCountsItsOwnSocketAndConnectionAndGivesBothBack() =
        recordedBlocking {
            mint().use { certificate ->
                withMintedCoreServer(realClock, certificate, onConnection = { awaitCancellation() }) { port ->
                    val mine = Ledgers()
                    val another = Ledgers()
                    val peer = candidatesDial(listOf(SocketAddress(IpAddress("127.0.0.1"), Port(port))), identity = "localhost")
                    val options =
                        coreTestOptions.withCertificateCheck(
                            QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(certificate.hash)),
                        )
                    val connected =
                        withContext(mine) {
                            assertIs<QuicConnect.Connected<QuicConnection>>(
                                connectQuicOnCore(peer, options, TransportConfig.Default.leaked(), 20.seconds),
                            )
                        }
                    assertEquals(1, mine.links.sockets.value, "the connect's socket is in its own ledger")
                    assertEquals(1, mine.conns.unreleased.value, "the connect's connection is in its own ledger")
                    assertEquals(0, another.links.sockets.value, "another endpoint's ledger holds none of it")
                    assertEquals(0, another.conns.unreleased.value, "another endpoint's ledger holds none of it")
                    connected.value.abort(QuicAppErrorCode(0))
                    withTimeout(HANG_GUARD) {
                        mine.links.sockets.first { it == 0 }
                        mine.conns.unreleased.first { it == 0 }
                    }
                    assertEquals(0, mine.links.sockets.value)
                    assertEquals(0, mine.conns.unreleased.value)
                }
            }
        }

    private companion object {
        /** Bounds a hang only: the ledger's own flow is what ends the wait. */
        val HANG_GUARD = 60.seconds
    }
}
