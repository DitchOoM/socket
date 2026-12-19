@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.internal.seat.GOODBYE_LIMIT
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val nodeNet: dynamic = js("require('net')")
private val nodeTls: dynamic = js("require('tls')")
private val nodeBytes: dynamic = js("(function (n) { return Buffer.alloc(n, 7); })")

private val HANG_GUARD = 20.seconds

/**
 * A graceful close on Node loses nothing, even with bytes the peer sent that this side never read. Destroying a socket whose
 * kernel buffer still holds the peer's bytes resets the connection (RFC 1122 4.2.2.13, RFC 2525 2.17), and a reset lets the
 * peer's system throw away what it has not read yet: our last message and our close_notify. The peers are Node's own `net` and
 * `tls` modules driven directly. The order is forced with no timing: the peer's flood is stuck against a socket that stopped
 * reading, this side writes and closes, and only then does the peer read.
 */
class NodeCloseDrainTests {
    /** Every test here drives Node's own `net` and `tls` modules, which a browser does not have: skipped there, for the whole class. */
    private fun nodeOnlyTest(block: suspend CoroutineScope.() -> Unit) =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            if (!isNodeJs) {
                println("[NodeCloseDrainTests] SKIP: a browser has no `net` or `tls` module to drive")
                return@runTestNoTimeSkipping
            }
            block()
        }

    private enum class Wire { Plain, Tls }

    private enum class Side { Client, Accepted }

    private enum class End { Fin, Reset }

    private data class Seen(
        val bytes: Long,
        val end: End,
    )

    /** One raw Node peer: paused until [readAll], so what it sees of the connection is only what is left once this side is done. */
    private class RawPeer(
        val socket: dynamic,
    ) {
        var bytes = 0L
        var ended = false
        var error: String? = null
        var closed = false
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
            socket.on("close") { _: dynamic ->
                closed = true
                over.complete(Unit)
            }
            socket.pause()
        }

        fun flood(count: Int) {
            socket.write(nodeBytes(count))
        }

        /** Bytes Node holds for this peer that the kernel did not take: its send buffer and the receiver's are full. */
        val queued: Int get() = (socket.writableLength as Number).toInt()

        fun readAll() {
            socket.on("data") { d: dynamic -> bytes += (d.length as Number).toLong() }
            socket.resume()
        }

        suspend fun seen(): Seen {
            withTimeout(HANG_GUARD) { over.await() }
            return Seen(bytes, if (error != null) End.Reset else End.Fin)
        }

        fun end() {
            socket.end()
        }

        fun destroy() {
            socket.destroy()
        }
    }

    private class Link(
        val ours: NodeSocket,
        val peer: RawPeer,
        val listener: PlatformTcpListener? = null,
        private val teardown: suspend () -> Unit,
    ) {
        /** Our Node socket, kept past the close so what became of it can be looked at. */
        val raw: dynamic = ours.netSocket.asDynamic()

        suspend fun teardown() {
            peer.destroy()
            teardown.invoke()
        }
    }

    /** Moves only when a test moves it. */
    private class SteppedClock : Clock {
        private var time = 0L

        override fun now(): Nanos = Nanos(time)

        override suspend fun sleepUntil(time: Nanos) {
            while (now().raw < time.raw) delay(1.milliseconds)
        }

        fun advance(by: Duration) {
            time += by.inWholeNanoseconds
        }
    }

    private fun steppedConfig(clock: SteppedClock) = TransportConfig.Default.leaked().withClocks(Clocks(clock, Clocks.System.wall))

    private suspend fun awaitTrue(
        what: String,
        condition: () -> Boolean,
    ) {
        try {
            withTimeout(HANG_GUARD) { while (!condition()) delay(2.milliseconds) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("never: $what", e)
        }
    }

    /**
     * A link of [wire] between a socket of this library ([side]: the one that dialled, or the one a server accepted) and a raw
     * Node peer that keeps its end open after ours when [peerHalfOpen].
     */
    private suspend fun CoroutineScope.link(
        side: Side,
        wire: Wire,
        peerHalfOpen: Boolean,
        config: TransportConfig = TransportConfig.Default.leaked(),
    ): Link =
        when (side) {
            Side.Client -> clientLink(wire, peerHalfOpen, config)
            Side.Accepted -> acceptedLink(wire, peerHalfOpen, config)
        }

    private fun plainOptions(peerHalfOpen: Boolean): dynamic {
        val options: dynamic = js("({})")
        options.allowHalfOpen = peerHalfOpen
        options.pauseOnConnect = true
        return options
    }

    private fun tlsOptions(peerHalfOpen: Boolean): dynamic {
        val options: dynamic = js("({})")
        options.key = AlpnTestCertificate.KEY_PEM
        options.cert = AlpnTestCertificate.CERT_PEM
        options.allowHalfOpen = peerHalfOpen
        return options
    }

    private suspend fun clientLink(
        wire: Wire,
        peerHalfOpen: Boolean,
        config: TransportConfig,
    ): Link {
        val accepted = CompletableDeferred<RawPeer>()
        val listening = CompletableDeferred<Unit>()
        val server: dynamic =
            when (wire) {
                Wire.Plain ->
                    nodeNet.createServer(plainOptions(peerHalfOpen)) { s: dynamic -> accepted.complete(RawPeer(s)) }
                Wire.Tls -> nodeTls.createServer(tlsOptions(peerHalfOpen)) { s: dynamic -> accepted.complete(RawPeer(s)) }
            }
        server.on("tlsClientError") { _: dynamic -> }
        server.listen(0, "127.0.0.1") { listening.complete(Unit) }
        listening.await()
        val port = (server.address().port as Number).toInt()
        val withWire = if (wire == Wire.Tls) config.withTls(TlsConfig.Insecure) else config
        val ours =
            TcpConnection
                .connect(Dial("127.0.0.1", port), withWire.withConnectTimeout(HANG_GUARD))
                .orReturn { error("no connection: $it") } as NodeSocket
        val peer = withTimeout(HANG_GUARD) { accepted.await() }
        return Link(ours, peer) { server.close { } }
    }

    private suspend fun CoroutineScope.acceptedLink(
        wire: Wire,
        peerHalfOpen: Boolean,
        config: TransportConfig,
    ): Link {
        val withWire = if (wire == Wire.Tls) config.withServerTls(testServerTls()) else config
        val server = PlatformTcpListener.allocate(withWire)
        val connections = server.bindLoopback()
        val accepted = CompletableDeferred<TcpConnection>()
        val collecting = launch { connections.collect { accepted.complete(it) } }
        val connected = CompletableDeferred<Unit>()
        val options: dynamic = js("({})")
        options.port = server.port()
        options.host = "127.0.0.1"
        options.allowHalfOpen = peerHalfOpen
        options.rejectUnauthorized = false
        val socket: dynamic =
            when (wire) {
                Wire.Plain -> nodeNet.connect(options) { connected.complete(Unit) }
                Wire.Tls -> nodeTls.connect(options) { connected.complete(Unit) }
            }
        val peer = RawPeer(socket)
        withTimeout(HANG_GUARD) { connected.await() }
        val ours = withTimeout(HANG_GUARD) { accepted.await() } as NodeSocket
        return Link(ours, peer, server) {
            collecting.cancel()
            server.close()
        }
    }

    /** Returns once our socket has stopped reading and the peer's flood is stuck behind it: bytes sit unread in our kernel buffer. */
    private suspend fun awaitUnread(link: Link) {
        val mine = link.raw
        awaitTrue("the peer's flood to be stuck against a socket that stopped reading") {
            (mine.readableLength as Number).toInt() >= (mine.readableHighWaterMark as Number).toInt() && link.peer.queued > 0
        }
    }

    private fun timersRunning(): Int = closeTimers.coroutineContext[Job]!!.children.count()

    /** The socket is gone and keeps nothing: only the one late-error listener left on it, and no goodbye timer left. */
    private suspend fun assertReleased(
        link: Link,
        timersBefore: Int,
    ) {
        awaitTrue("our socket to be destroyed") { link.raw.destroyed == true }
        // One listener stays, which swallows the late failure of a write still queued as the socket went: it keeps nothing.
        awaitTrue("the socket's listeners to go") {
            listOf("data", "end", "close").all { (link.raw.listenerCount(it) as Number).toInt() == 0 } &&
                (link.raw.listenerCount("error") as Number).toInt() <= 1
        }
        awaitTrue("the goodbye timer to go") { timersRunning() <= timersBefore }
    }

    private suspend fun CoroutineScope.sendAndClose(
        link: Link,
        times: Int = 1,
    ) {
        link.peer.flood(FLOOD)
        awaitUnread(link)
        link.ours.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
        repeat(times) { link.ours.close() }
    }

    private suspend fun everythingThenTheEnd(
        side: Side,
        wire: Wire,
        twice: Boolean,
    ) {
        val timers = timersRunning()
        coroutineScope {
            val link = link(side, wire, peerHalfOpen = true)
            try {
                sendAndClose(link, if (twice) 2 else 1)
                link.peer.readAll()
                assertEquals(Seen(14, End.Fin), link.peer.seen(), "what the peer saw of the connection")
                // The peer still holds its end open: the drain keeps the connection, so nothing resets it however slow this side is.
                assertFalse(link.raw.destroyed == true, "the socket was destroyed while the peer's end was still open")
                assertEquals(null, link.peer.error, "the connection was reset while the peer's end was still open")
                link.peer.end()
                assertReleased(link, timers)
                assertEquals(null, link.peer.error, "the connection ended in a reset")
            } finally {
                link.teardown()
            }
        }
    }

    @Test
    fun aPlainClientClosedWithUnreadBytesIsEndedByAFinAfterItsData() =
        nodeOnlyTest { everythingThenTheEnd(Side.Client, Wire.Plain, twice = false) }

    @Test
    fun aTlsClientClosedWithUnreadBytesIsEndedByAFinAfterItsData() =
        nodeOnlyTest { everythingThenTheEnd(Side.Client, Wire.Tls, twice = false) }

    @Test
    fun aPlainAcceptedSocketClosedWithUnreadBytesIsEndedByAFinAfterItsData() =
        nodeOnlyTest { everythingThenTheEnd(Side.Accepted, Wire.Plain, twice = false) }

    @Test
    fun aTlsAcceptedSocketClosedWithUnreadBytesIsEndedByAFinAfterItsData() =
        nodeOnlyTest { everythingThenTheEnd(Side.Accepted, Wire.Tls, twice = false) }

    @Test
    fun aPlainClientClosedTwiceChangesNothing() = nodeOnlyTest { everythingThenTheEnd(Side.Client, Wire.Plain, twice = true) }

    @Test
    fun aTlsAcceptedSocketClosedTwiceChangesNothing() = nodeOnlyTest { everythingThenTheEnd(Side.Accepted, Wire.Tls, twice = true) }

    @Test
    fun anAbortDuringTheDrainResetsAtOnce() =
        nodeOnlyTest {
            val timers = timersRunning()
            for (side in Side.values()) {
                coroutineScope {
                    val link = link(side, Wire.Plain, peerHalfOpen = true)
                    try {
                        sendAndClose(link)
                        link.peer.readAll()
                        assertEquals(Seen(14, End.Fin), link.peer.seen())
                        assertFalse(link.raw.destroyed == true, "the socket was destroyed before any abort")
                        link.ours.abort()
                        // At once: no peer end and no clock step is needed for the socket to go.
                        assertTrue(link.raw.destroyed == true, "an abort during the drain left the socket up")
                        assertReleased(link, timers)
                        // Whatever the peer sends to the gone connection meets the reset.
                        link.peer.socket.write(nodeBytes(1))
                        awaitTrue("the peer to see the reset") { link.peer.error != null || link.peer.closed }
                    } finally {
                        link.teardown()
                    }
                }
            }
        }

    @Test
    fun anAbortAfterTheDrainEndedIsSafe() =
        nodeOnlyTest {
            val timers = timersRunning()
            val link = link(Side.Client, Wire.Plain, peerHalfOpen = false)
            try {
                link.ours.close()
                assertReleased(link, timers)
                link.ours.abort()
                link.ours.close()
                assertEquals(null, link.peer.error)
            } finally {
                link.teardown()
            }
        }

    @Test
    fun aPeerThatNeverEndsLosesItsConnectionAtTheLimitOnTheConfigsClock() =
        nodeOnlyTest {
            for (side in Side.values()) {
                val timers = timersRunning()
                val clock = SteppedClock()
                coroutineScope {
                    val link = link(side, Wire.Plain, peerHalfOpen = true, config = steppedConfig(clock))
                    try {
                        link.ours.close()
                        link.peer.readAll()
                        assertEquals(Seen(0, End.Fin), link.peer.seen())
                        // A second later by the wall is nothing: the limit is on the config's clock, which has not moved.
                        delay(1.seconds)
                        assertFalse(link.raw.destroyed == true, "the socket was destroyed before the limit")
                        assertEquals(timers + 1, timersRunning(), "the drain's one timer")
                        // What the peer still sends is read and dropped.
                        link.peer.socket.write(nodeBytes(100))
                        delay(100.milliseconds)
                        assertFalse(link.raw.destroyed == true, "the socket was destroyed by bytes the peer sent")
                        clock.advance(GOODBYE_LIMIT)
                        assertReleased(link, timers)
                    } finally {
                        link.teardown()
                    }
                }
            }
        }

    @Test
    fun aCloseWithAWriteStillOwedSendsEverythingThenTheEnd() =
        nodeOnlyTest {
            for (side in Side.values()) {
                val timers = timersRunning()
                coroutineScope {
                    val link = link(side, Wire.Plain, peerHalfOpen = false)
                    try {
                        // The peer reads nothing yet, so the write cannot finish: it is owed when the close comes.
                        val writing =
                            async {
                                link.ours.write(bytesOf("y".repeat(OWED))).fold({ }, { error("not sent: $it") })
                            }
                        awaitTrue("the write to be stuck behind the peer") { (link.raw.writableLength as Number).toInt() > 0 }
                        link.ours.close()
                        assertTrue(writing.isActive, "the close returned only once the write was out")
                        link.peer.readAll()
                        assertEquals(Seen(OWED.toLong(), End.Fin), link.peer.seen())
                        writing.await()
                        assertReleased(link, timers)
                    } finally {
                        link.teardown()
                    }
                }
            }
        }

    @Test
    fun manyClosesAtOnceEndEveryConnectionWithItsDataAndNoTimerStays() =
        nodeOnlyTest {
            val timers = timersRunning()
            coroutineScope {
                val links = (0 until MANY).map { link(Side.Client, Wire.Plain, peerHalfOpen = false) }
                try {
                    links.forEach { it.ours.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") }) }
                    links.map { async { it.ours.close() } }.awaitAll()
                    links.forEach { it.peer.readAll() }
                    links.forEach { assertEquals(Seen(14, End.Fin), it.peer.seen()) }
                    links.forEach { assertReleased(it, timers) }
                } finally {
                    links.forEach { it.teardown() }
                }
            }
        }

    @Test
    fun aServerThatStopsKeepsItsConnections_andTheirCloseStillDrainsWithTheirData() =
        nodeOnlyTest {
            for (wire in Wire.values()) {
                val timers = timersRunning()
                coroutineScope {
                    val link = link(Side.Accepted, wire, peerHalfOpen = true)
                    try {
                        sendAndClose(link, times = 0)
                        // The stop returns at once and leaves the connection as it was: its owner ends it, as on every platform.
                        link.listener!!.close()
                        assertFalse(link.raw.destroyed == true, "the stop destroyed the connection")
                        link.ours.close()
                        // The peer's end never comes: the connection drains with its data all the same.
                        link.peer.readAll()
                        assertEquals(Seen(14, End.Fin), link.peer.seen())
                        assertFalse(link.raw.destroyed == true, "the connection was destroyed while the peer's end was still open")
                        link.peer.end()
                        assertReleased(link, timers)
                        assertEquals(null, link.peer.error, "the connection ended in a reset")
                    } finally {
                        link.teardown()
                    }
                }
            }
        }

    @Test
    fun aFailureStillDestroysAtOnce() =
        nodeOnlyTest {
            val timers = timersRunning()
            val link = link(Side.Client, Wire.Plain, peerHalfOpen = true)
            try {
                link.peer.socket.resetAndDestroy()
                assertReleased(link, timers)
            } finally {
                link.teardown()
            }
        }

    private companion object {
        /** More than Node's read buffer and the kernel's two buffers on a loopback connection hold. */
        const val FLOOD = 32 * 1024 * 1024
        const val OWED = 8 * 1024 * 1024
        const val MANY = 16
    }
}
