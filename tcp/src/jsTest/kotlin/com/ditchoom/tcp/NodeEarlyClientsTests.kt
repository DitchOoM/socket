@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What Node accepted before anything collected [NodeTcpListener.bind]'s flow is that collector's first connections. The order is
 * forced by what Node itself did, not by time: each test waits until Node's own server emitted the accept (and, for a reset one,
 * the close) of the connection, as [AcceptSpy] hears it, and only then collects. Without that wait a client accepted late would be
 * collected as a live one and the bug would not show. The listener under test keeps no hook for this.
 */
private val nodeTls: dynamic = js("require('tls')")
private val setImmediate: dynamic = js("setImmediate")
private val nodeNet: dynamic = js("require('net')")

/**
 * Listens to Node's own server for [event] on [port]: the spy wraps `emit` of Node's `net.Server`, which `tls.Server` inherits, and
 * calls [onSocket] with each socket after the listeners that were there (the listener under test among them) ran. Returns what
 * puts `emit` back.
 */
private val installAcceptSpy: dynamic =
    js(
        """(function (port, event, onSocket) {
            var proto = require('net').Server.prototype;
            var own = Object.prototype.hasOwnProperty.call(proto, 'emit');
            var original = proto.emit;
            proto.emit = function (name, socket) {
                var result = original.apply(this, arguments);
                if (name === event) {
                    var address = this.address();
                    if (address && address.port === port) onSocket(socket);
                }
                return result;
            };
            return function () { if (own) proto.emit = original; else delete proto.emit; };
        })""",
    )

/** What Node's server did on one port: how many connections it accepted, and how many of those it saw closed. */
private class AcceptSpy(
    port: Int,
    event: String,
) {
    private var accepted = 0
    private var closed = 0
    private val waiters = mutableListOf<Pair<() -> Boolean, CompletableDeferred<Unit>>>()
    private val restore: () -> Unit =
        installAcceptSpy(port, event) { socket: dynamic ->
            accepted++
            socket.once("close") { _: dynamic ->
                closed++
                changed()
            }
            changed()
        }.unsafeCast<() -> Unit>()

    private fun changed() {
        waiters.toList().forEach { (holds, waiter) -> if (holds()) waiter.complete(Unit) }
    }

    private suspend fun until(
        what: String,
        holds: () -> Boolean,
    ) {
        if (holds()) return
        val waiter = CompletableDeferred<Unit>()
        val entry = holds to waiter
        waiters.add(entry)
        try {
            withTimeout(20.seconds) { waiter.await() }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("expected $what; Node accepted $accepted and saw $closed closed", e)
        } finally {
            waiters.remove(entry)
        }
    }

    /** Returns once Node's server has accepted [count] connections in all. */
    suspend fun accepted(count: Int) = until("$count accepted") { accepted >= count }

    /** Returns once [count] of the accepted connections were closed (reset by their peer, or destroyed). */
    suspend fun closed(count: Int) = until("$count closed") { closed >= count }

    fun stop() = restore()
}

class NodeEarlyClientsTests {
    private fun nodeOnlyTest(block: suspend CoroutineScope.() -> Unit) =
        runTestNoTimeSkipping {
            if (!isNodeJs) {
                println("[NodeEarlyClientsTests] SKIP: a browser has no `net` module to accept connections")
                return@runTestNoTimeSkipping
            }
            block()
        }

    private class Bound(
        val server: NodeTcpListener,
        val accepted: Flow<TcpConnection>,
        val client: TcpConfig,
        val spy: AcceptSpy,
    ) {
        private val scope = CoroutineScope(SupervisorJob())
        private val taken = Channel<TcpConnection>(Channel.UNLIMITED)
        private var collecting: Job? = null

        /** Starts the one collection of the flow, as a server's accept loop does; what it takes is [next]'s. */
        fun collect() {
            collecting = scope.launch { accepted.collect { taken.send(it) } }
        }

        suspend fun next(): TcpConnection = withTimeout(20.seconds) { taken.receive() }

        /** Ends the collection the way a cancelled accept loop does. */
        suspend fun stopCollecting() {
            collecting?.cancelAndJoin()
        }

        suspend fun end() {
            spy.stop()
            scope.cancel()
            server.close()
        }

        suspend fun dial(): TcpConnection =
            TcpConnection.connect(Dial(LOOPBACK_V4, server.port()), client).orReturn { error("no connection: $it") }
    }

    private suspend fun bound(
        tls: Boolean,
        backlog: Int = 0,
    ): Bound {
        val config = TcpConfig.server(TransportConfig.Default.leaked(), tls = if (tls) testServerTls() else ServerTls.Plaintext)
        val server = NodeTcpListener(config)
        val accepted =
            server.bind(
                BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral),
                if (backlog ==
                    0
                ) {
                    Backlog.OsDefault
                } else if (backlog == 0) {
                    Backlog.OsDefault
                } else {
                    Backlog.AtMost(backlog)
                },
            )
        val base = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
        val spy = AcceptSpy(server.port().number, if (tls) "secureConnection" else "connection")
        return Bound(server, accepted, TcpConfig.client(base, tls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext), spy)
    }

    private suspend fun earlyInOrder(tls: Boolean) {
        val bound = bound(tls)
        try {
            val clients = mutableListOf<TcpConnection>()
            for (i in 0 until 3) {
                val client = bound.dial().also { it.write { writeText("early $i") }.getOrElse { error("not written: $it") } }
                clients.add(client)
                // One at a time, so the order Node accepted them in is the order they were made in.
                bound.spy.accepted(i + 1)
            }
            bound.collect()
            val taken = (0 until 3).map { bound.next() }
            assertEquals(listOf("early 0", "early 1", "early 2"), taken.map { it.readString(deadline = 10.seconds) })
            taken.forEach { it.close() }
            clients.forEach { it.close() }
        } finally {
            bound.end()
        }
    }

    private suspend fun earlySentAndEnded(tls: Boolean) {
        val bound = bound(tls)
        try {
            val client = bound.dial()
            client.write { writeText("bye") }.getOrElse { error("not written: $it") }
            client.shutdownWrite()
            bound.spy.accepted(1)
            bound.collect()
            val connection = bound.next()
            assertEquals("bye", connection.readString(deadline = 10.seconds))
            assertNull(connection.readCopyOrNull(Deadline.Within(10.seconds)), "the peer's end follows what it sent")
            connection.write { writeText("ack") }.getOrElse { error("not written: $it") }
            assertEquals("ack", client.readString(deadline = 10.seconds))
            connection.close()
            client.close()
        } finally {
            bound.end()
        }
    }

    /** A raw Node client, connected (and handshaken, over TLS), whose TCP connection the returned function resets. */
    private suspend fun rawPeer(
        bound: Bound,
        tls: Boolean,
    ): () -> Unit {
        val ready = CompletableDeferred<Unit>()
        val port = bound.server.port()
        val raw: dynamic = nodeNet.connect(js("({ port: port, host: '127.0.0.1' })"))
        raw.on("error") { _: dynamic -> }
        if (tls) {
            val peer: dynamic = nodeTls.connect(js("({ socket: raw, rejectUnauthorized: false })"))
            peer.on("error") { _: dynamic -> }
            peer.on("secureConnect") { ready.complete(Unit) }
        } else {
            raw.on("connect") { ready.complete(Unit) }
        }
        withTimeout(20.seconds) { ready.await() }
        return { raw.resetAndDestroy() }
    }

    private suspend fun nextEventLoopTurn() {
        val turned = CompletableDeferred<Unit>()
        setImmediate { turned.complete(Unit) }
        turned.await()
    }

    private suspend fun earlyReset(tls: Boolean) {
        val bound = bound(tls)
        try {
            val reset = rawPeer(bound, tls)
            bound.spy.accepted(1)
            // One turn of Node's event loop after the accept, no more: a reset sent in the very turn of a TLS accept is never
            // reported by Node's server socket at all (seen on Linux), so there would be nothing to wait for.
            nextEventLoopTurn()
            // Accepted, then reset while it waited: gone from the waiting ones before anyone collects.
            reset()
            bound.spy.closed(1)
            val keeper = bound.dial().also { it.write { writeText("keeper") }.getOrElse { error("not written: $it") } }
            bound.spy.accepted(2)
            bound.collect()
            val first = bound.next()
            assertEquals("keeper", first.readString(deadline = 10.seconds), "the reset connection is not handed out")
            first.close()
            keeper.close()
        } finally {
            bound.end()
        }
    }

    @Test
    fun anEarlyPlainClientIsTheFirstConnection() = nodeOnlyTest { earlyInOrder(tls = false) }

    @Test
    fun anEarlyTlsClientIsTheFirstConnection() = nodeOnlyTest { earlyInOrder(tls = true) }

    @Test
    fun anEarlyPlainClientThatSentAndEndedIsReadable() = nodeOnlyTest { earlySentAndEnded(tls = false) }

    @Test
    fun anEarlyTlsClientThatSentAndEndedIsReadable() = nodeOnlyTest { earlySentAndEnded(tls = true) }

    @Test
    fun anEarlyPlainClientThatResetIsNotHandedOut() = nodeOnlyTest { earlyReset(tls = false) }

    @Test
    fun anEarlyTlsClientThatResetIsNotHandedOut() = nodeOnlyTest { earlyReset(tls = true) }

    @Test
    fun whatWaitsPastTheBacklogIsRefusedAndTheRestKeepsItsOrder() =
        nodeOnlyTest {
            val bound = bound(tls = false, backlog = 2)
            try {
                val first = bound.dial().also { it.write { writeText("a") }.getOrElse { error("not written: $it") } }
                bound.spy.accepted(1)
                val second = bound.dial().also { it.write { writeText("b") }.getOrElse { error("not written: $it") } }
                bound.spy.accepted(2)
                val surplus = bound.dial()
                // Node accepted a third, and the queue of two did not keep it.
                bound.spy.accepted(3)
                assertNull(surplus.readCopyOrNull(Deadline.Within(10.seconds)), "the refused client sees its connection end")
                bound.collect()
                val taken = listOf(bound.next(), bound.next())
                assertEquals(listOf("a", "b"), taken.map { it.readString(deadline = 10.seconds) })
                taken.forEach { it.close() }
                listOf(first, second, surplus).forEach { it.close() }
            } finally {
                bound.end()
            }
        }

    @Test
    fun aSecondCollectionAfterTheFirstEndedEndsAtOnce() =
        nodeOnlyTest {
            val bound = bound(tls = false)
            try {
                val client = bound.dial()
                bound.spy.accepted(1)
                bound.collect()
                val taken = bound.next()
                taken.close()
                bound.stopCollecting()
                client.close()
                assertTrue(withTimeout(20.seconds) { bound.accepted.toList() }.isEmpty(), "a closed server accepts nothing more")
            } finally {
                bound.end()
            }
        }

    @Test
    fun whatNobodyCollectedIsEndedByClose() =
        nodeOnlyTest {
            val bound = bound(tls = false)
            val client = bound.dial()
            bound.spy.accepted(1)
            bound.end()
            assertNull(client.readCopyOrNull(Deadline.Within(10.seconds)), "the waiting client sees its connection end")
            client.close()
        }
}
