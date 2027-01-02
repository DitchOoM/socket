package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.orThrow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Every way a TCP socket ends releases its file descriptor, counted on the process's descriptor table.
 *
 * Network.framework closes a connection's descriptor on its own queue after `nw_connection_cancel`, so
 * after each path the count is polled for up to [SETTLE] before it is compared with the baseline. The
 * baseline is taken after warm-up cycles, so descriptors Network.framework opens once per process
 * (its shared agents and kqueues) are not counted as leaks; [SLACK] covers the few it opens lazily
 * during a path. A leak is one descriptor per cycle, far above [SLACK] for [CYCLES] cycles.
 *
 * The assertion is on the count, not on `EMFILE`, so it holds under a CI runner's high `ulimit -n`.
 */
@OptIn(NativeRuntimeApi::class)
class AppleDescriptorReleaseTests {
    private val table = ArrayList<Row>()

    private data class Row(
        val path: String,
        val cycles: Int,
        val baseline: Int,
        val peak: Int,
        val final: Int,
    )

    /** What a server does with each connection it accepts. */
    private fun interface Handler {
        suspend fun handle(peer: TcpConnection)
    }

    private val readThenClose =
        Handler { peer ->
            try {
                drain(peer)
            } finally {
                peer.closeInBackground()
            }
        }

    /** Answers nothing and reads nothing for [HOLD], then closes: the connection a silent or unreading peer holds. */
    private val holdThenClose =
        Handler { peer ->
            try {
                delay(HOLD)
            } finally {
                peer.closeInBackground()
            }
        }

    /** Reads the first bytes, then closes: what a plain server does with a TLS ClientHello. */
    private val readOnceThenClose =
        Handler { peer ->
            try {
                try {
                    peer.read(Deadline.Within(5.seconds)) { skip() }.fold({ }, { })
                } catch (_: TransportException) {
                }
            } finally {
                peer.closeInBackground()
            }
        }

    private val closeAtOnce = Handler { peer -> peer.closeInBackground() }

    /** Reads [socket] to its end; whether it said anything. */
    private suspend fun drain(socket: TcpConnection): Boolean {
        var spoke = false
        while (true) {
            try {
                socket.read(Deadline.Within(5.seconds)) { skip() }.fold({ spoke = true }, { return spoke })
            } catch (_: TransportException) {
                return spoke
            }
        }
    }

    /**
     * [readThenClose] for clients that come faster than they are accepted. macOS keeps [KERNEL_QUEUE] connections for a listener and
     * resets the next one in its `connect`, so every [CAUGHT_UP_EVERY] cycles one client speaks and waits
     * until it was served: the kernel hands them out in order, so none is left before it.
     */
    private inner class CatchingUp {
        private val served = Channel<Unit>(Channel.UNLIMITED)
        val handler =
            Handler { peer ->
                val spoke =
                    try {
                        drain(peer)
                    } finally {
                        peer.closeInBackground()
                    }
                if (spoke) served.send(Unit)
            }

        suspend fun afterCycle(
            cycle: Int,
            port: Int,
        ) {
            if (cycle % CAUGHT_UP_EVERY != 0) return
            val last = connectRawTcpPeer(port)
            last.write(byteArrayOf(1))
            last.close()
            served.receive()
        }
    }

    private suspend fun withServer(
        handler: Handler,
        host: String? = LOOPBACK_V4,
        block: suspend CoroutineScope.(port: Int) -> Unit,
    ) {
        val server = PlatformTcpListener.allocate()
        val accepted = server.bind(if (host == null) BindTo.Ephemeral else BindTo.at(IpAddress(host), LocalPort.Ephemeral))
        coroutineScope {
            val collector =
                launch(Dispatchers.Default) {
                    accepted.collect { peer -> launch { handler.handle(peer.asTestConnection()) } }
                }
            try {
                block(server.port().number)
            } finally {
                server.close()
                collector.cancelAndJoin()
            }
        }
    }

    /**
     * Runs [cycle] [WARM_UP] times, takes the baseline, runs it [cycles] more times tracking the peak,
     * waits up to [SETTLE] for the count to come back, and asserts it did.
     */
    private suspend fun assertReleased(
        path: String,
        cycles: Int = CYCLES,
        collectWhileSettling: Boolean = false,
        cycle: suspend (Int) -> Unit,
    ) {
        repeat(WARM_UP) { cycle(it) }
        settle(openDescriptorCount(), collectWhileSettling = false)
        val baseline = openDescriptorCount()
        var peak = baseline
        repeat(cycles) {
            cycle(it)
            peak = maxOf(peak, openDescriptorCount())
        }
        // Waits for the baseline itself, so a close still in flight is not mistaken for the slack.
        val final = settle(baseline, collectWhileSettling)
        table += Row(path, cycles, baseline, peak, final)
        assertTrue(
            final <= baseline + SLACK,
            "$path: $final descriptors open after $cycles cycles, baseline $baseline (peak $peak, allowed slack $SLACK)",
        )
    }

    /** Polls until the count is at most [target] or [SETTLE] has passed; the last count. */
    private suspend fun settle(
        target: Int,
        collectWhileSettling: Boolean,
    ): Int {
        val start = TimeSource.Monotonic.markNow()
        var count = openDescriptorCount()
        while (count > target && start.elapsedNow() < SETTLE) {
            if (collectWhileSettling) GC.collect()
            delay(50.milliseconds)
            count = openDescriptorCount()
        }
        return count
    }

    private fun report() {
        println("DESCRIPTOR-TABLE path | cycles | baseline | peak | final")
        table.forEach { println("DESCRIPTOR-TABLE ${it.path} | ${it.cycles} | ${it.baseline} | ${it.peak} | ${it.final}") }
    }

    private fun scenario(block: suspend CoroutineScope.() -> Unit) {
        try {
            runTestNoTimeSkipping(timeout = 240.seconds, block = block)
        } finally {
            report()
        }
    }

    @Test
    fun clientConnectsAndCloses() =
        scenario {
            withServer(readThenClose) { port ->
                assertReleased("client closes") {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    socket.close()
                }
            }
        }

    @Test
    fun peerClosesFirstThenClientReadsEndAndCloses() =
        scenario {
            withServer(closeAtOnce) { port ->
                assertReleased("peer closes, client reads end, closes") {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    drain(socket.asTestConnection())
                    socket.close()
                }
            }
        }

    @Test
    fun peerClosesAndClientReadsEndButNeverCloses() =
        scenario {
            withServer(closeAtOnce) { port ->
                // The peer's end ends reads only (the socket may still write), so the connection is released when the
                // unclosed socket is collected, which runs its cleaner: the count is waited on with collections, not on
                // the runtime's periodic one (about 10 s after the last, the length of SETTLE).
                assertReleased("peer closes, client reads end, no close", collectWhileSettling = true) {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    drain(socket.asTestConnection())
                }
            }
        }

    @Test
    fun peerClosesAndClientDropsTheSocketUnread() =
        scenario {
            withServer(closeAtOnce) { port ->
                assertReleased("peer closes, client drops socket unread, collected", collectWhileSettling = true) {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                }
            }
        }

    /** A protocol client that reads the peer's last message and stops reading, as a closing handshake does. */
    @Test
    fun peerSendsThenClosesAndClientStopsReadingWithoutClosing() =
        scenario {
            val farewell =
                Handler { peer ->
                    peer.write { writeText("bye") }.orThrow()
                    peer.closeInBackground()
                }
            withServer(farewell) { port ->
                assertReleased("peer sends then closes, client reads data, drops", collectWhileSettling = true) {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    socket.read(Deadline.Within(5.seconds)) { skip() }.fold({ }, { })
                }
            }
        }

    @Test
    fun refusedConnect() =
        scenario {
            assertReleased("connection refused") {
                val socket = TcpConnection.allocate()
                try {
                    socket.open(Dial("127.0.0.1", REFUSED_PORT))
                } catch (_: TransportException) {
                }
                socket.close()
            }
        }

    @Test
    fun connectCancelledMidConnect() =
        scenario {
            withServer(readThenClose) { port ->
                assertReleased("connect cancelled mid-connect") { index ->
                    val socket = TcpConnection.allocate()
                    val connecting = launch(Dispatchers.Default) { socket.open(Dial("127.0.0.1", port)) }
                    // Cancel at a different point of the establishment each cycle.
                    delay((index % 5).milliseconds)
                    connecting.cancelAndJoin()
                    socket.close()
                }
            }
        }

    @Test
    fun connectTimesOutAgainstASilentTlsServer() =
        scenario {
            withServer(holdThenClose) { port ->
                assertReleased("tls connect timeout", cycles = 10) {
                    try {
                        openOrThrow(
                            "127.0.0.1",
                            port,
                            TransportConfig.Default.leaked().withConnectTimeout(1.seconds),
                            tls = TlsConfig.Default,
                        ).closeInBackground()
                    } catch (_: TransportException) {
                    }
                }
            }
        }

    @Test
    fun tlsHandshakeAgainstAPlainTcpListenerFails() =
        scenario {
            withServer(readOnceThenClose) { port ->
                assertReleased("tls against plain tcp listener", cycles = 50) {
                    try {
                        openOrThrow(
                            "127.0.0.1",
                            port,
                            TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                            tls = TlsConfig.Default,
                        ).closeInBackground()
                    } catch (_: TransportException) {
                    }
                }
            }
        }

    @Test
    fun readTimesOutThenClose() =
        scenario {
            withServer(readThenClose) { port ->
                assertReleased("read times out, close") {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    socket.read(Deadline.Within(20.milliseconds)) { skip() }.fold({ }, { })
                    socket.close()
                }
            }
        }

    @Test
    fun boundedWriteTimesOutThenClose() =
        scenario {
            // The server accepts and does not read, so the client's send buffers fill and a write blocks.
            withServer(holdThenClose) { port ->
                assertReleased("write times out, close", cycles = 20) {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    try {
                        while (true) {
                            val chunk = BufferFactory.Default.allocate((1 shl 20).bytes)
                            chunk.position(chunk.limit())
                            chunk.resetForRead()
                            socket.writeOrThrow(chunk, 100.milliseconds)
                        }
                    } catch (_: TransportException) {
                    }
                    socket.close()
                }
            }
        }

    @Test
    fun closeTwice() =
        scenario {
            withServer(readThenClose) { port ->
                assertReleased("close twice") {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    socket.close()
                    socket.close()
                }
            }
        }

    @Test
    fun closeRacesAPendingRead() =
        scenario {
            withServer(readThenClose) { port ->
                assertReleased("close races pending read") {
                    val socket = TcpConnection.allocate()
                    socket.open(Dial("127.0.0.1", port))
                    val reading = async(Dispatchers.Default) { socket.read(Deadline.Within(5.seconds)) { skip() } }
                    yield()
                    launch(Dispatchers.Default) { socket.close() }
                    reading.await()
                    socket.close()
                }
            }
        }

    @Test
    fun acceptedSocketsWhoseClientVanished() =
        scenario {
            val server = CatchingUp()
            withServer(server.handler) { port ->
                assertReleased("accepted socket, client resets") { cycle ->
                    val peer = connectRawTcpPeer(port)
                    peer.reset()
                    server.afterCycle(cycle, port)
                }
            }
        }

    @Test
    fun acceptedSocketsWhoseClientClosedGracefully() =
        scenario {
            val server = CatchingUp()
            withServer(server.handler) { port ->
                assertReleased("accepted socket, client closes gracefully") { cycle ->
                    val peer = connectRawTcpPeer(port)
                    peer.close()
                    server.afterCycle(cycle, port)
                }
            }
        }

    @Test
    fun serverClosesWithAcceptedSocketsNobodyTook() =
        scenario {
            assertReleased("server closes with untaken connections", cycles = 50) {
                val server = PlatformTcpListener.allocate()
                server.bindLoopback()
                val peers = List(3) { connectRawTcpPeer(server.port().number) }
                delay(20.milliseconds)
                server.close()
                peers.forEach { it.close() }
            }
        }

    @Test
    fun connectRacerLosersAreReleased() =
        scenario {
            // The racer is given both loopback families, so the listener is the dual-stack wildcard: a loopback-only one would
            // refuse the ::1 attempt and leave the test with no loser to release.
            withServer(readThenClose, host = null) { port ->
                val both =
                    HostResolver {
                        Resolution.Resolved(listOf(IpAddress("127.0.0.1"), IpAddress("::1")))
                    }
                assertReleased("connect racer, staggered") {
                    val config =
                        TransportConfig.Default
                            .leaked()
                            .withNameResolution(
                                NameResolution.Via(both),
                            ).withConnectPacing(
                                (ConnectPacing.Staggered.of(ConnectPacing.Staggered.MIN) as ConnectPacing.Staggered.Made.Ok).pacing,
                            )
                    val socket = TcpConnection.allocate(config)
                    socket.open(Dial("localhost", port))
                    socket.close()
                }
            }
        }

    private companion object {
        const val CYCLES = 200
        const val WARM_UP = 3

        /** `kern.ipc.somaxconn`, as Darwin ships it. */
        const val KERNEL_QUEUE = 128
        const val CAUGHT_UP_EVERY = KERNEL_QUEUE / 2
        const val SLACK = 6
        val SETTLE = 10.seconds
        val HOLD = 1500.milliseconds
    }
}
