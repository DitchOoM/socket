@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.NetworkMonitorSource
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.trace.TraceSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A connect that fails before its connection starts releases everything its setup made, each once: the sockaddrs it
 * encoded, quiche's connection and its infos, the scope its observers run in, the socket, the memory and the loop seat
 * it took, whatever step failed. Each test fails two connects on a set of two loops: a seat not given back sends the
 * second to a second loop.
 */
class CoreConnectSetupFailureTests {
    private val qlogDir: File = Files.createTempDirectory("core-setup-failure").toFile()
    private val rigs = ArrayList<Rig>()

    @AfterTest
    fun cleanUp() {
        rigs.forEach { it.loops.close() }
        qlogDir.deleteRecursively()
    }

    @Test
    fun aConnectQuicheRefusesFreesTheSockaddrsArgumentsSocketAndSeatOnce() =
        recordedBlocking {
            val rig = Rig()
            rig.api.failConnect = true
            rig.connectFailsTwice()
            assertEquals(0, rig.api.connFrees.get(), "no quiche connection was made")
            rig.assertReleasedOnce(FreeCountingFactory.Site.SockAddr, FreeCountingFactory.Site.ConnectArgs)
        }

    @Test
    fun aConnectFailingWhileItBuildsItsPartsFreesQuichesConnectionSockaddrsSocketAndSeatOnce() =
        recordedBlocking {
            val rig = Rig()
            rig.connectFailsTwice(wrapIo = { throw InjectedFailure() })
            assertEquals(2, rig.api.connFrees.get(), "each quiche connection is freed once")
            rig.assertReleasedOnce(FreeCountingFactory.Site.SockAddr)
        }

    @Test
    fun aConnectFailingWhileItComposesItsConnectionFreesTheInfosItMadeOnce() =
        recordedBlocking {
            val rig = Rig()
            rig.api.failAfterInfos = true
            rig.connectFailsTwice()
            assertEquals(2, rig.api.connFrees.get(), "each quiche connection is freed once")
            assertEquals(2, rig.api.recvInfoFrees.get(), "each connection's receive info is freed once")
            assertEquals(2, rig.api.sendInfoFrees.get(), "each connection's send info is freed once")
            rig.assertReleasedOnce(FreeCountingFactory.Site.SockAddr)
        }

    @Test
    fun aConnectFailingAfterItsPartsAreBuiltReleasesQuicheTheSockaddrsTheScopeTheSocketAndTheSeatOnce() =
        recordedBlocking {
            val rig = Rig()
            rig.api.failQlog = true
            rig.connectFailsTwice()
            assertEquals(2, rig.api.connFrees.get(), "each quiche connection is freed once")
            rig.assertReleasedOnce(FreeCountingFactory.Site.SockAddr)
            rig.monitor.assertEveryObserverEnded()
        }

    private inner class Rig {
        val api = FailingApi(platformQuicheApi())
        val monitor = WatchedMonitor()
        val factory =
            FreeCountingFactory(
                BufferPool.io,
                setOf(FreeCountingFactory.Site.EdgeMemory, FreeCountingFactory.Site.SockAddr, FreeCountingFactory.Site.ConnectArgs),
            )
        private val shim: NetShim
        private val fdCloses = AtomicInteger()
        private val links = CountingLinks()
        val loops: LoopSet

        init {
            assumeNativeStack()
            val native = testNetStack as NetStack.Native
            shim = native.shim
            val counting =
                object : NetShim by shim {
                    override fun close(fd: Int): Int {
                        fdCloses.incrementAndGet()
                        return shim.close(fd)
                    }
                }
            loops = LoopSet(LOOPS, stack = NetStack.Native(counting, native.waits), links = links.links)
            rigs.add(this)
        }

        suspend fun connectFailsTwice(wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it }) {
            repeat(ATTEMPTS) { connectFails(wrapIo) }
        }

        /** Connects to a peer that never answers, through [wrapIo], and requires the injected failure. */
        private suspend fun connectFails(wrapIo: (DatagramBatchIo) -> DatagramBatchIo) {
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
                val capture =
                    QuicTraceCapture(
                        captureFor = {
                            QuicConnectionCapture(
                                sink = TraceSink { },
                                qlog = QlogTarget.File(File(qlogDir, "client.sqlog").path),
                            )
                        },
                        qlog = QlogDeclaration.NotBudgeted,
                        recordNetworkObservations = true,
                    )
                val failed =
                    runCatching {
                        withContext(Dispatchers.IO) {
                            coreConnect(
                                mismatch = MismatchResponse.Fail,
                                host = "127.0.0.1",
                                port = silent.localPort,
                                serverName = "localhost",
                                options =
                                    coreTestOptions.copy(
                                        trace = Tracing.Captured(capture),
                                        networkMonitor = NetworkMonitorSource.Supplied(monitor),
                                    ),
                                factory = factory,
                                api = api,
                                deadline = ConnectDeadline.after(10.seconds),
                                readPolicy = Deadline.Within(10.seconds),
                                writePolicy = Deadline.Within(10.seconds),
                                wrapIo = wrapIo,
                                loops = loops,
                                flight = TEST_FLIGHT,
                            )
                        }
                    }.exceptionOrNull()
                if (generateSequence(
                        failed,
                    ) { it.cause }.none { it is InjectedFailure }
                ) {
                    fail("the connect did not fail as injected: $failed")
                }
            }
        }

        fun assertReleasedOnce(vararg expected: FreeCountingFactory.Site) {
            // A socket is closed once, as a descriptor of the shim (direct io) or as a link of the engine (link io).
            assertEquals(ATTEMPTS, fdCloses.get() + links.closes, "each connect's socket is closed once")
            assertEquals(1, loops.countsOfStarted().size, "loops started: a failed connect kept its seat on the first")
            val buffers = factory.edgeBuffers()
            // The memory a socket of the direct io takes per connect is counted too (below); a link takes its receive memory from
            // the loop, not the connect.
            for (site in expected) {
                assertTrue(buffers.any { it.site == site }, "the connect allocated a $site buffer through the counting factory")
            }
            val notOnce = buffers.filter { it.frees.get() != 1 }.map { it.toString() }
            assertEquals(emptyList(), notOnce, "buffers of the failed connect not freed exactly once")
        }
    }

    /** An api that counts quiche connection frees and fails `connect` or the qlog naming when told to. */
    private class FailingApi(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        val connFrees = AtomicInteger()

        @Volatile var failConnect = false

        @Volatile var failQlog = false

        /** Fails the composition of the connection once quiche's infos for its path were made. */
        @Volatile var failAfterInfos = false

        @Volatile private var infosMade = false

        val recvInfoFrees = AtomicInteger()
        val sendInfoFrees = AtomicInteger()

        override fun sendInfoNew(): QuicheSendInfo = inner.sendInfoNew().also { infosMade = failAfterInfos }

        override fun sockAddrFamily(addr: Long): Int =
            if (infosMade) {
                infosMade = false
                throw InjectedFailure()
            } else {
                inner.sockAddrFamily(addr)
            }

        override fun recvInfoFree(info: QuicheRecvInfo) {
            recvInfoFrees.incrementAndGet()
            inner.recvInfoFree(info)
        }

        override fun sendInfoFree(info: QuicheSendInfo) {
            sendInfoFrees.incrementAndGet()
            inner.sendInfoFree(info)
        }

        override fun connect(
            serverNameAddr: Long,
            serverNameLen: Int,
            scidAddr: Long,
            scidLen: Int,
            localAddr: Long,
            localAddrLen: Int,
            peerAddr: Long,
            peerAddrLen: Int,
            config: QuicheConfig,
        ): QuicheConn =
            if (failConnect) {
                throw InjectedFailure()
            } else {
                inner.connect(serverNameAddr, serverNameLen, scidAddr, scidLen, localAddr, localAddrLen, peerAddr, peerAddrLen, config)
            }

        override fun connFree(conn: QuicheConn) {
            connFrees.incrementAndGet()
            inner.connFree(conn)
        }

        override fun connSetQlogPath(
            conn: QuicheConn,
            path: String,
            title: String,
            desc: String,
        ): Boolean = if (failQlog) throw InjectedFailure() else inner.connSetQlogPath(conn, path, title, desc)
    }

    /** A monitor that counts the collections of its state that began and those that ended. */
    private class WatchedMonitor : NetworkMonitor {
        private val began = AtomicInteger()
        private val ended = AtomicInteger()
        private val real = MutableStateFlow<NetworkState>(NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Unobserved))

        override val state: StateFlow<NetworkState> =
            object : StateFlow<NetworkState> by real {
                override suspend fun collect(collector: FlowCollector<NetworkState>): Nothing {
                    began.incrementAndGet()
                    try {
                        real.collect(collector)
                    } finally {
                        ended.incrementAndGet()
                    }
                }
            }

        override fun close() = Unit

        /** An observer launched into a scope nobody cancelled begins and never ends. */
        suspend fun assertEveryObserverEnded() {
            within(SETTLE) { began.get() > 0 }
            within(SETTLE) { ended.get() == began.get() }
            assertEquals(began.get(), ended.get(), "observers of the failed connect's network that never ended")
        }
    }

    private class InjectedFailure : RuntimeException("injected")

    private companion object {
        const val LOOPS = 2
        const val ATTEMPTS = 2
        val SETTLE: Duration = 2.seconds

        suspend fun within(
            bound: Duration,
            done: () -> Boolean,
        ) {
            val mark = TimeSource.Monotonic.markNow()
            while (!done() && mark.elapsedNow() < bound) delay(10.milliseconds)
        }
    }
}
