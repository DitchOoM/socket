package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A core endpoint's datagrams start at the 1200 bytes every path carries, and grow only as probes are acknowledged. */
class CoreDatagramSizeTests {
    /** A link of 1280 bytes: a datagram over it is lost, as the path refuses it with DF set; the others go on. */
    private class SmallLink(
        private val real: EndpointLinks,
    ) : EndpointLinks by real {
        private val single = ConcurrentHashMap<Int, SendBatch>()

        override fun send(batch: SendBatch): BatchSent {
            val one =
                single.computeIfAbsent(batch.lane) { lane ->
                    val bytes =
                        (
                            NativeBytes.of(
                                BufferFactory.Default.allocate(batch.limits.maxDatagramSize.bytes),
                            ) as Addressed.Native
                        ).bytes
                    SendBatch(bytes, BatchLimits(1, batch.limits.maxDatagramSize), lane)
                }
            for (n in 0 until batch.pending) {
                if (batch.lengthOf(n) > LINK) continue
                one.storage.copyFrom(batch.storage, batch.offsetOf(n), 0, batch.lengthOf(n))
                one.commit(batch.lengthOf(n), batch.writtenOf(n), batch.targetOf(n))
                real.send(one)
                one.took(one.pending)
            }
            return BatchSent.All
        }
    }

    @Test
    fun theOptionsAreProbedWhereTheCoreSizesItsDatagrams() {
        val plain = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
        assertEquals(PmtuDiscovery.Off, plain.pmtuDiscovery)
        assertEquals(PmtuDiscovery.Probing, plain.sizedBy(DatagramSize.Probed).pmtuDiscovery)
        assertEquals(plain, plain.sizedBy(DatagramSize.Configured))
    }

    @Test
    fun aProbedEndpointsFirstWindowIsTwelveDatagramsUnlessTheOptionsNameOne() {
        val plain = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
        assertEquals<InitialCongestionWindow>(
            (InitialCongestionWindow.Packets.of(12L) as InitialCongestionWindow.Packets.Made.Ok).window,
            plain.sizedBy(DatagramSize.Probed).initialCongestionWindow,
        )
        assertEquals<InitialCongestionWindow>(
            (InitialCongestionWindow.Packets.of(40L) as InitialCongestionWindow.Packets.Made.Ok).window,
            plain
                .withInitialCongestionWindow(
                    (InitialCongestionWindow.Packets.of(40L) as InitialCongestionWindow.Packets.Made.Ok).window,
                ).sizedBy(DatagramSize.Probed)
                .initialCongestionWindow,
        )
    }

    @Test
    fun aProbedClientEchoesOverALinkOf1280BytesAndAConfiguredOneDoesNot() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreDatagramSizeTests::class) {
                assertTrue(
                    echoesOverTheSmallLink(DatagramSize.Probed, GUARD, coreTestOptions.forServer()),
                    "starting at 1200, the connection fits the link",
                )
                // The negative never succeeds at any speed, so its wait is only as long as the bytes need to be seen not to cross;
                // the exact claim, with a virtual clock, is CoreDatagramSizeVirtualTests.
                assertFalse(
                    echoesOverTheSmallLink(
                        DatagramSize.Configured,
                        NEGATIVE,
                        coreTestOptions
                            .withIdleTimeout(
                                (IdleTimeout.After.of(NEGATIVE_SERVER_IDLE) as IdleTimeout.After.Made.Ok).timeout,
                            ).forServer(),
                    ),
                    "the 1350-byte datagrams never cross it",
                )
            }
        }

    private suspend fun echoesOverTheSmallLink(
        size: DatagramSize,
        bound: Duration,
        serverOptions: QuicServerOptions,
    ): Boolean {
        var echoed = false
        withCoreEchoServer(realClock, options = serverOptions) { server ->
            val client =
                try {
                    coreConnect(
                        mismatch = MismatchResponse.Fail,
                        host = Host("127.0.0.1"),
                        port = server.port,
                        identity = Host("localhost"),
                        options = coreTestOptions,
                        factory = BufferFactory.Default,
                        api = loadQuicheApi(),
                        deadline = ConnectDeadline.after(bound, realClock.clocks),
                        readPolicy = Deadline.Within(bound),
                        writePolicy = Deadline.Within(bound),
                        wrapIo = { SmallLink(it) },
                        flight = TEST_FLIGHT,
                        datagramSize = size,
                        loops = realClock.loops,
                    )
                } catch (failed: QuicCloseException) {
                    return@withCoreEchoServer
                }
            echoed =
                withTimeoutOrNull(bound) { echoOver(client.connection.openStream(), Random(5).nextBytes(64 * 1024)) } != null
            // A close that waits for what the link never carried to be acknowledged is the wait this test does not measure.
            // Nothing reads the connection again, so it is abandoned: closeNow keeps what no read took for a caller that still reads.
            if (echoed) client.connection.close(QuicError.NoError) else client.connection.abandon(QuicError.NoError)
        }
        return echoed
    }

    private companion object {
        const val LINK = 1280
        val GUARD = 5.seconds
        val NEGATIVE = 1.seconds

        /** The server of the negative run holds the half-open connection of a client that gave up until its idle timeout; its teardown waits for that. */
        val NEGATIVE_SERVER_IDLE = 2.seconds
    }
}
