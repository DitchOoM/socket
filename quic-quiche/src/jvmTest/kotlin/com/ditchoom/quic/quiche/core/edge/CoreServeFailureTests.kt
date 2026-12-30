@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.SocketMemoryFailed
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.InternalDatagramLoopApi
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A serve that fails partway leaves nothing behind and frees nothing twice: whatever it opened (its memory, the poller,
 * the quiche config, the socket) has exactly one releaser, before the loop is built and after.
 */
class CoreServeFailureTests {
    @Test
    fun aServeFailingWhileItConfiguresQuicheReleasesThePollerConfigAndMemoryOnce(): Unit =
        recordedBlocking {
            val rig = Rig()
            rig.failConfiguring = true
            assertFailsWith<InjectedFailure> { rig.serve(wrapIo = { it }) }
            assertEquals(1, rig.pollerCloses, "the poller is closed once")
            assertEquals(1, rig.configFrees, "the quiche config is freed once")
            assertEquals(0, rig.socketCloses, "no socket was opened")
            rig.assertMemoryFreedOnce()
        }

    /** The socket's io is wrapped after the server's memory hold is made: its address and token keys exist by then. */
    @Test
    fun aServeFailingBeforeItsLoopIsBuiltReleasesThePollerConfigAndSocketOnce(): Unit =
        recordedBlocking {
            val rig = Rig()
            assertFailsWith<InjectedFailure> { rig.serve(wrapIo = { throw InjectedFailure() }) }
            rig.assertEachReleasedOnce()
        }

    /** The socket learns it was placed in the caller's first pass, on a loop that holds its endpoint: that pass fails. */
    @Test
    fun aCallerDrivenServeFailingAfterItsLoopIsBuiltReleasesThePollerConfigAndSocketOnce(): Unit =
        recordedBlocking {
            val rig = Rig()
            assertFailsWith<InjectedFailure> { rig.serve(wrapIo = rig::countingIoFailingPlaced) }
            rig.assertEachReleasedOnce()
            assertEquals(1, rig.ioCloses, "the endpoint's socket is closed once")
        }

    @Test
    fun aServeWhoseTokenKeysFailPartwayFreesTheKeysItMadeOnce(): Unit =
        recordedBlocking {
            val rig = Rig(FreeCountingFactory.Refusal.At(FreeCountingFactory.Site.AddressTokens, nth = 3))
            val thrown = assertFailsWith<SocketMemoryFailed> { rig.serve(wrapIo = { it }) }
            // A coroutine that rethrows it wraps it in a copy of itself: what the factory threw is at the end.
            assertIs<FreeCountingFactory.Refused>(generateSequence(thrown as Throwable) { it.cause }.last())
            val made = rig.factory.edgeBuffers().count { it.site == FreeCountingFactory.Site.AddressTokens }
            assertEquals(2, made, "the token keys' buffers made before the refused one")
            rig.assertEachReleasedOnce()
        }

    private class Rig(
        refusal: FreeCountingFactory.Refusal = FreeCountingFactory.Refusal.None,
    ) {
        private val shim: NetShim
        val api: QuicheApi = loadQuicheApi()
        var pollerCloses = 0
        var configFrees = 0
        val links = CountingLinks()
        var ioCloses = 0
        var failConfiguring = false
        val factory =
            FreeCountingFactory(
                BufferFactory.Default,
                setOf(FreeCountingFactory.Site.EdgeMemory, FreeCountingFactory.Site.SockAddr, FreeCountingFactory.Site.AddressTokens),
                refusal,
            )

        init {
            assumeNativeStack()
            shim = (testNetStack as NetStack.Native).shim
        }

        /** The server's one socket, a link of the engine, closed. */
        val socketCloses: Int get() = links.closes

        private val countingShim =
            object : NetShim by shim {
                override fun pollerClose(poller: Long) {
                    pollerCloses++
                    shim.pollerClose(poller)
                }
            }

        private val countingApi =
            object : QuicheApi by api {
                override fun configFree(config: QuicheConfig) {
                    configFrees++
                    api.configFree(config)
                }

                override fun configSetApplicationProtos(
                    config: QuicheConfig,
                    protosAddr: Long,
                    protosLen: Int,
                ): Int = if (failConfiguring) throw InjectedFailure() else api.configSetApplicationProtos(config, protosAddr, protosLen)
            }

        /** Counts its closes, and fails the loop's placing of it. */
        fun countingIoFailingPlaced(inner: EndpointLinks): EndpointLinks =
            object : EndpointLinks by inner {
                override fun placed(): Unit = throw InjectedFailure()

                override fun close(): SocketClosed {
                    ioCloses++
                    return inner.close()
                }
            }

        fun serve(wrapIo: (EndpointLinks) -> EndpointLinks) =
            recordedBlocking {
                coreServe(
                    mismatch = MismatchResponse.Fail,
                    bind = InetSocketAddress("127.0.0.1", 0).toPeerKey(),
                    tls = coreTlsConfig(),
                    options = options().forServer(),
                    factory = factory,
                    api = countingApi,
                    readPolicy = Deadline.Within(10.seconds),
                    writePolicy = Deadline.Within(10.seconds),
                    wrapIo = wrapIo,
                    // Address validation gives the server its token keys, which its memory hold frees with the rest.
                    config = ServerConfig(addressValidation = AddressValidation.Retry(), clocks = realClock.clocks),
                    driver = LoopDriver.Caller,
                    links = links.links,
                    stack = NetStack.Native(countingShim, (testNetStack as NetStack.Native).waits),
                    clock = realClock,
                )
            }

        fun assertEachReleasedOnce() {
            assertEquals(1, pollerCloses, "the poller is closed once")
            assertEquals(1, configFrees, "the quiche config is freed once")
            assertEquals(1, socketCloses, "the socket (a link of the engine) is closed once")
            assertMemoryFreedOnce()
        }

        fun assertMemoryFreedOnce() {
            val buffers = factory.edgeBuffers()
            assertTrue(buffers.isNotEmpty(), "the serve took its memory through the counting factory")
            val notOnce = buffers.filter { it.frees.get() != 1 }.map { it.toString() }.distinct()
            assertEquals(emptyList(), notOnce, "server buffers not freed exactly once")
        }

        private fun options() =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }

    private class InjectedFailure : RuntimeException("injected")
}
