@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.AddressValidation
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.NativeLinks
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.nativeLinks
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
            assertFailsWith<FreeCountingFactory.Refused> { rig.serve(wrapIo = { it }) }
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
        var fdCloses = 0
        var linkCloses = 0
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

        /** The server's one socket, closed through whichever lane opened it: a descriptor of the shim, or a link of the engine. */
        val socketCloses: Int get() = fdCloses + linkCloses

        private val countingShim =
            object : NetShim by shim {
                override fun pollerClose(poller: Long) {
                    pollerCloses++
                    shim.pollerClose(poller)
                }

                override fun close(fd: Int): Int {
                    fdCloses++
                    return shim.close(fd)
                }
            }

        /** The stack's links, each of which counts its close; the engine opens as it always does. */
        private val countingLinks: () -> NativeLinks = {
            val real = nativeLinks()
            if (real !is NativeLinks.Engine) {
                real
            } else {
                NativeLinks.Engine(
                    object : DatagramEngine {
                        override fun open(spec: LinkSpec): Opened =
                            when (val opened = real.engine.open(spec)) {
                                is Opened.Link -> opened.copy(link = countingLink(opened.link))
                                is Opened.Refused -> opened
                            }
                    },
                    real.probe,
                    real.watch,
                    real.clients,
                )
            }
        }

        private fun countingLink(inner: DatagramLink): DatagramLink =
            object : DatagramLink by inner {
                override fun close(): LinkClosed {
                    linkCloses++
                    return inner.close()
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
        fun countingIoFailingPlaced(inner: DatagramBatchIo): DatagramBatchIo =
            object : DatagramBatchIo by inner {
                override fun placed(): Unit = throw InjectedFailure()

                override fun close(): SocketClosed {
                    ioCloses++
                    return inner.close()
                }
            }

        fun serve(wrapIo: (DatagramBatchIo) -> DatagramBatchIo) =
            recordedBlocking {
                coreServe(
                    mismatch = MismatchResponse.Fail,
                    bind = InetSocketAddress("127.0.0.1", 0).toPathKey(),
                    tls = coreTlsConfig(),
                    options = options(),
                    factory = factory,
                    api = countingApi,
                    readPolicy = Deadline.Within(10.seconds),
                    writePolicy = Deadline.Within(10.seconds),
                    wrapIo = wrapIo,
                    // Address validation gives the server its token keys, which its memory hold frees with the rest.
                    config = ServerConfig(addressValidation = AddressValidation.Retry()),
                    driver = LoopDriver.Caller,
                    links = countingLinks,
                    stack = NetStack.Native(countingShim, (testNetStack as NetStack.Native).waits),
                )
            }

        fun assertEachReleasedOnce() {
            assertEquals(1, pollerCloses, "the poller is closed once")
            assertEquals(1, configFrees, "the quiche config is freed once")
            assertEquals(1, socketCloses, "the socket is closed once, as a descriptor of the shim or as a link of the engine")
            assertMemoryFreedOnce()
        }

        fun assertMemoryFreedOnce() {
            val buffers = factory.edgeBuffers()
            assertTrue(buffers.isNotEmpty(), "the serve took its memory through the counting factory")
            val notOnce = buffers.filter { it.frees.get() != 1 }.map { it.toString() }.distinct()
            assertEquals(emptyList(), notOnce, "server buffers not freed exactly once")
        }

        private fun options() =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(30.seconds),
            )
    }

    private class InjectedFailure : RuntimeException("injected")
}
