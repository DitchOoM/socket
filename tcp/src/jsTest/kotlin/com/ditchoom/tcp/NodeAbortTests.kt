@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Clocks
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val netModule: dynamic = js("require('net')")
private val tlsModule: dynamic = js("require('tls')")
private val processObject: dynamic = js("process")
private val setImmediateFn: dynamic = js("setImmediate")
private val allocBytes: dynamic = js("(function (n) { return Buffer.alloc(n, 7); })")

private val GUARD = 20.seconds

/**
 * `abort()` on Node ends a connection at once, plain or TLS, from the client or from a server's accepted connection, and never
 * throws. Node refuses `resetAndDestroy()` on a `TLSSocket`, so a TLS connection resets the TCP socket beneath it. Each test drives
 * a raw Node peer and orders its steps by Node's own events (turns of the event loop), never by time; the 20 s is only a hang guard.
 */
class NodeAbortTests {
    private fun nodeOnlyTest(block: suspend CoroutineScope.() -> Unit) =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (!isNodeJs) {
                println("[NodeAbortTests] SKIP: a browser has no `net` or `tls` module to drive")
                return@runTestNoTimeSkipping
            }
            block()
        }

    private enum class Wire { Plain, Tls }

    private enum class Side { Client, Accepted }

    /** One raw Node peer. It reads nothing until [read], so what reaches it is only what is left once this side is done. */
    private class Peer(
        val socket: dynamic,
    ) {
        var error: String? = null
        var ended = false
        var bytes = 0L
        private val over = CompletableDeferred<Unit>()

        init {
            socket.on("error") { e: dynamic ->
                error = (e.code ?: e.message).toString()
                over.complete(Unit)
            }
            socket.on("end") { _: dynamic ->
                ended = true
                over.complete(Unit)
            }
            socket.on("close") { _: dynamic -> over.complete(Unit) }
            socket.pause()
        }

        /** Starts reading: the end of the connection, or its reset, now reaches the peer. */
        fun read() {
            socket.on("data") { d: dynamic -> bytes += (d.length as Number).toLong() }
            socket.resume()
        }

        suspend fun over() = withTimeout(GUARD) { over.await() }
    }

    private class Link(
        val ours: NodeSocket,
        val peer: Peer,
        private val teardown: suspend () -> Unit,
    ) {
        /** Our Node socket, kept past the abort so what became of it can be looked at. */
        val raw: dynamic = ours.netSocket.asDynamic()

        /** How many times the connection told its owner it was gone. */
        var released = 0
            private set

        init {
            val before = ours.onReleased
            ours.onReleased = {
                released++
                before?.invoke()
            }
        }

        suspend fun teardown() {
            peer.socket.destroy()
            teardown.invoke()
        }
    }

    private suspend fun nextEventLoopTurn() {
        val turned = CompletableDeferred<Unit>()
        setImmediateFn { turned.complete(Unit) }
        turned.await()
    }

    /** Turns of Node's event loop until [condition] holds: ordered by what Node did, not by a clock. */
    private suspend fun turnsUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        try {
            withTimeout(GUARD) { while (!condition()) nextEventLoopTurn() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("never: $what", e)
        }
    }

    /** Anything Node's event loop throws at the process while [block] runs and until the sockets have settled. */
    private suspend fun noThrowFromTheEventLoop(block: suspend () -> Unit) {
        val thrown = mutableListOf<String>()
        val handler: (dynamic) -> Unit = { e -> thrown.add(e.toString()) }
        processObject.on("uncaughtException", handler)
        try {
            block()
            // Two more turns: what Node reports late (a queued write failing as the socket goes) comes in them.
            nextEventLoopTurn()
            nextEventLoopTurn()
        } finally {
            processObject.removeListener("uncaughtException", handler)
        }
        assertEquals(emptyList(), thrown, "Node threw from its event loop")
    }

    private suspend fun CoroutineScope.link(
        side: Side,
        wire: Wire,
        config: TransportConfig = TransportConfig.Default.leaked(),
    ): Link =
        when (side) {
            Side.Client -> clientLink(wire, config)
            Side.Accepted -> acceptedLink(wire, config)
        }.also {
            // A TLS 1.3 server writes its session ticket right after the handshake, in the turn it finished it. A reset in that turn
            // fails that write, and the TLS layer reports it as an end, not as the reset: one turn on, the connection is quiet.
            if (wire == Wire.Tls) nextEventLoopTurn()
        }

    private suspend fun clientLink(
        wire: Wire,
        config: TransportConfig,
    ): Link {
        val accepted = CompletableDeferred<Peer>()
        val listening = CompletableDeferred<Unit>()
        val options: dynamic = js("({})")
        options.allowHalfOpen = true
        options.key = AlpnTestCertificate.KEY_PEM
        options.cert = AlpnTestCertificate.CERT_PEM
        val server: dynamic =
            when (wire) {
                Wire.Plain -> netModule.createServer(options) { s: dynamic -> accepted.complete(Peer(s)) }
                Wire.Tls -> tlsModule.createServer(options) { s: dynamic -> accepted.complete(Peer(s)) }
            }
        server.on("tlsClientError") { _: dynamic -> }
        server.listen(0, "127.0.0.1") { listening.complete(Unit) }
        listening.await()
        val port = (server.address().port as Number).toInt()
        val clientTls: ClientTls = if (wire == Wire.Tls) TlsConfig.Insecure else ClientTls.Plaintext
        val ours =
            TcpConnection
                .connect(Dial("127.0.0.1", port), config.withConnectTimeout(GUARD), clientTls)
                .orReturn { error("no connection: $it") } as NodeSocket
        val peer = withTimeout(GUARD) { accepted.await() }
        return Link(ours, peer) { server.close { } }
    }

    private suspend fun CoroutineScope.acceptedLink(
        wire: Wire,
        config: TransportConfig,
    ): Link {
        val serverTls: ServerTls = if (wire == Wire.Tls) testServerTls() else ServerTls.Plaintext
        val server = PlatformTcpListener.allocate(TcpConfig.server(config, tls = serverTls))
        val connections = server.bindLoopback()
        val accepted = CompletableDeferred<TcpConnection>()
        val collecting = launch { connections.collect { accepted.complete(it) } }
        val connected = CompletableDeferred<Unit>()
        val options: dynamic = js("({})")
        options.port = server.port()
        options.host = "127.0.0.1"
        options.allowHalfOpen = true
        options.rejectUnauthorized = false
        val socket: dynamic =
            when (wire) {
                Wire.Plain -> netModule.connect(options) { connected.complete(Unit) }
                Wire.Tls -> tlsModule.connect(options) { connected.complete(Unit) }
            }
        val peer = Peer(socket)
        withTimeout(GUARD) { connected.await() }
        val ours = withTimeout(GUARD) { accepted.await() } as NodeSocket
        return Link(ours, peer) {
            collecting.cancel()
            server.close()
        }
    }

    /** What every abort leaves, at once: released one time, the socket gone, and nothing owed to a timer. */
    private fun assertAbortedAtOnce(
        link: Link,
        what: String,
    ) {
        assertEquals(1, link.released, "$what: the connection was released once")
        assertTrue(!link.ours.isOpen, "$what: the connection is still open")
    }

    /** The peer's connection ended by a reset (not by an end): the reset reached it. */
    private suspend fun assertPeerSawReset(
        link: Link,
        what: String,
        // A peer that only reads is not told of a reset by macOS while its receive buffer still holds bytes (its next write is).
        peerWrites: Boolean = false,
    ) {
        link.peer.read()
        if (peerWrites) link.peer.socket.write(allocBytes(1))
        try {
            link.peer.over()
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("$what: the peer never saw its connection end (ended=${link.peer.ended}, bytes=${link.peer.bytes})", e)
        }
        if (peerWrites) {
            // The peer's system names the reset by what it was doing when it came (ECONNRESET reading, EPIPE writing): that it ended
            // in an error and not in an end is the fact.
            assertTrue(link.peer.error != null && !link.peer.ended, "$what: the peer's connection ended in ${link.peer.error ?: "an end"}")
        } else {
            assertEquals("ECONNRESET", link.peer.error, "$what: the peer's error")
        }
    }

    private suspend fun everyConnection(test: suspend CoroutineScope.(Side, Wire, String) -> Unit) {
        for (wire in Wire.values()) {
            for (side in Side.values()) {
                coroutineScope { test(side, wire, "$side over $wire") }
            }
        }
    }

    @Test
    fun anIdleAbortResetsTheConnection() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        link.ours.abort()
                        assertAbortedAtOnce(link, what)
                        assertPeerSawReset(link, what)
                        turnsUntil("$what: our socket to be gone") { link.raw.destroyed == true }
                    }
                    assertEquals(1, link.released, "$what: released once, still")
                } finally {
                    link.teardown()
                }
            }
        }

    @Test
    fun anAbortFailsAParkedRead() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        // Run up to where it waits: it asked Node for more and nothing came.
                        val reading = async(start = CoroutineStart.UNDISPATCHED) { runCatching { link.ours.readString(deadline = GUARD) } }
                        assertTrue(reading.isActive, "$what: the read did not park")
                        link.ours.abort()
                        assertAbortedAtOnce(link, what)
                        val failure = withTimeout(GUARD) { reading.await() }.exceptionOrNull()
                        assertTrue(
                            (failure is TransportException && failure.failure is TransportFailure.Closed),
                            "$what: the parked read failed with $failure",
                        )
                        assertPeerSawReset(link, what)
                    }
                } finally {
                    link.teardown()
                }
            }
        }

    @Test
    fun anAbortFailsAParkedWrite() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        // The peer reads nothing, so the write cannot finish: bytes queue in Node past what the kernel took.
                        val writing =
                            async(start = CoroutineStart.UNDISPATCHED) { runCatching { link.ours.write(bytesOf("y".repeat(OWED))) } }
                        turnsUntil("$what: the write to be stuck behind the peer") {
                            (link.raw.writableLength as Number).toInt() > 0
                        }
                        assertEquals(0, link.released, "$what: released before the abort")
                        assertTrue(link.raw.destroyed != true, "$what: destroyed before the abort")
                        link.ours.abort()
                        assertAbortedAtOnce(link, what)
                        val outcome =
                            try {
                                withTimeout(GUARD) { writing.await() }
                            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                                throw AssertionError("$what: the parked write never returned after the abort", e)
                            }
                        val failed = outcome.exceptionOrNull() != null || outcome.getOrThrow().fold({ false }, { true })
                        assertTrue(failed, "$what: the parked write did not fail: $outcome")
                        assertPeerSawReset(link, what, peerWrites = true)
                    }
                } finally {
                    link.teardown()
                }
            }
        }

    @Test
    fun anAbortTwiceChangesNothing() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        link.ours.abort()
                        link.ours.abort()
                        assertAbortedAtOnce(link, what)
                        assertPeerSawReset(link, what)
                        link.ours.abort()
                        turnsUntil("$what: our socket to be gone") { link.raw.destroyed == true }
                    }
                    assertEquals(1, link.released, "$what: released once, still")
                } finally {
                    link.teardown()
                }
            }
        }

    @Test
    fun anAbortAfterOurEndWasSentDestroysAtOnce() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        link.ours.close()
                        // Our end is out and the peer saw it; its own end stays open, so this side is draining.
                        link.peer.read()
                        link.peer.over()
                        assertTrue(link.peer.ended, "$what: the peer saw our end")
                        assertEquals(null, link.peer.error, "$what: nothing reset the connection yet")
                        turnsUntil("$what: our end to be flushed") { link.raw.writableFinished == true }
                        link.ours.abort()
                        // At once: no end from the peer and no goodbye limit is needed for the socket to go. Whether the system
                        // still sends a reset after a shutdown is its own: the peer already has our end, so no assertion on it.
                        assertAbortedAtOnce(link, what)
                        link.peer.socket.end()
                        turnsUntil("$what: our socket to be gone") { link.raw.destroyed == true }
                    }
                    assertEquals(1, link.released, "$what: released once, still")
                } finally {
                    link.teardown()
                }
            }
        }

    @Test
    fun anAbortInTheTurnOfTheCloseEndsTheConnectionWithAnEnd() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        // Our end is still being sent: libuv refuses a reset then, so the connection is destroyed and the peer sees an end.
                        link.ours.close()
                        link.ours.abort()
                        assertAbortedAtOnce(link, what)
                        link.peer.read()
                        link.peer.over()
                        assertTrue(link.peer.ended, "$what: the peer saw an end")
                        assertEquals(null, link.peer.error, "$what: the peer's error")
                    }
                } finally {
                    link.teardown()
                }
            }
        }

    /** Moves only when a test moves it. */
    private class SteppedClock : Clock {
        private var time = 0L

        override fun now(): Nanos = Nanos(time)

        override suspend fun sleepUntil(time: Nanos) {
            while (now().raw < time.raw) nextTurn()
        }

        fun advance(by: Duration) {
            time += by.inWholeNanoseconds
        }

        private suspend fun nextTurn() {
            val turned = CompletableDeferred<Unit>()
            setImmediateFn { turned.complete(Unit) }
            turned.await()
        }
    }

    @Test
    fun aGoodbyeThatPassedItsLimitDestroysTheConnectionWithoutThrowing() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val clock = SteppedClock()
                val link = link(side, wire, TransportConfig.Default.leaked().withClocks(Clocks(clock, Clocks.System.wall)))
                try {
                    noThrowFromTheEventLoop {
                        link.ours.close()
                        link.peer.read()
                        link.peer.over()
                        assertTrue(link.peer.ended, "$what: the peer saw our end")
                        assertEquals(0, link.released, "$what: released before the limit")
                        // The peer's end never comes: the limit, on the config's clock, ends the connection.
                        clock.advance(GOODBYE_LIMIT)
                        turnsUntil("$what: our socket to be gone") { link.raw.destroyed == true }
                        assertEquals(1, link.released, "$what: released once")
                    }
                } finally {
                    link.teardown()
                }
            }
        }

    @Test
    fun aCancelledWriteLeavesTheConnectionUpWithoutThrowing() =
        nodeOnlyTest {
            everyConnection { side, wire, what ->
                val link = link(side, wire)
                try {
                    noThrowFromTheEventLoop {
                        val writing =
                            launch(start = CoroutineStart.UNDISPATCHED) { link.ours.write(bytesOf("y".repeat(OWED))) }
                        turnsUntil("$what: the write to be stuck behind the peer") { (link.raw.writableLength as Number).toInt() > 0 }
                        // Node is handed a staging copy, so a cancelled write leaves at once and its message finishes from the copy.
                        writing.cancel()
                        writing.join()
                        assertTrue(link.raw.destroyed != true, "$what: a cancelled write must not end the connection")
                        assertEquals(0, link.released, "$what: nothing was released")
                        assertTrue((link.raw.writableLength as Number).toInt() > 0, "$what: the message is still going out from the copy")
                    }
                } finally {
                    link.teardown()
                }
            }
        }

    private companion object {
        /** More than Node's buffers and the kernel's two on a loopback connection hold. */
        const val OWED = 32 * 1024 * 1024
    }
}
