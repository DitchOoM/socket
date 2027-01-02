@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.Placement
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A listener, and a client socket the caller owns, give the process's I/O pool every run back once they are closed, however
 * the connection between them went. The pool's count is read until it is no higher than before (to a wide bound only a
 * failure reaches), and a step that leaves runs out is named with what was out after each step.
 */
class ListenerGivesBuffersBackTests {
    /** The address the kernel picks as this host's source towards a documentation-prefix destination; `connect` sends nothing. */
    private fun hostInterfaceAddress(target: String = "192.0.2.1"): String? =
        runCatching {
            java.net.DatagramSocket().use { socket ->
                socket.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName(target), 9))
                socket.localAddress
                    .takeUnless { it.isAnyLocalAddress }
                    ?.hostAddress
                    ?.substringBefore('%')
            }
        }.getOrNull()

    /** Each shared client loop set's datagram class and how many of its loops have started: a started loop stays parked and keeps its buffers. */
    private suspend fun startedLoops(): String =
        OnSetupLane.run { sharedSets() }.joinToString { "${it.datagrams}:${it.countsOfStarted().size}/${it.size}" }

    private fun out(): Int {
        IdleReadBank.process.drain()
        return PoolRuns.out()
    }

    /**
     * Suspends until every connection [ledgers] counted has been released: the library says when, in the ledger of the endpoints
     * this scenario ran under, and a connection's runs go back to the pool in its release, on its loop, after the call that closed it returned.
     * The guard bounds a release that never comes (only a failure reaches it), and the runs still out are then told by the scenario.
     */
    private suspend fun awaitReleased(ledgers: Ledgers) {
        withTimeoutOrNull(HANG_GUARD) { ledgers.conns.unreleased.first { it == 0 } }
    }

    /**
     * Suspends until [channel], a channel the caller lent, is free of its claim: the library lets go of the claim once the io's
     * pump ended and its slots were freed, which is after the connection was released (the pump's receiver ends on its own
     * coroutine, once the caller's socket closed). The guard bounds a claim that never lets go, and the runs still out are then
     * told by the scenario.
     */
    private suspend fun awaitChannelFree(channel: AnyPeerDatagramChannel) {
        withTimeoutOrNull(HANG_GUARD) { LentChannels.claimed.first { held -> held.none { it === channel } } }
    }

    /** Runs [body], which reports what it did as steps; fails by step when the pool is not back to where it began. */
    private fun scenario(
        name: String,
        body: suspend CoroutineScope.(step: (String) -> Unit) -> Unit,
    ) = recordedBlocking(Dispatchers.IO) {
        // The scenario's own tallies: everything it connects or serves runs under them, so nothing of another test is in them.
        val ledgers = Ledgers()
        val before = out()
        val setsBefore = startedLoops()
        val steps = ArrayList<String>()
        withContext(ledgers) { body { steps += "$it=${out() - before}" } }
        awaitReleased(ledgers)
        val after = out() - before
        val setsAfter = startedLoops()
        println("KEEPS $name: after=$after steps=$steps shared loops started before=$setsBefore after=$setsAfter")
        if (after > 0) {
            fail(
                "$name left $after runs out after everything closed; out above the start, by step: $steps; shared loops started " +
                    "before=$setsBefore after=$setsAfter; ${PoolRuns.describe()}",
            )
        }
    }

    private fun options(timeout: Duration = 10.seconds) = coreTestOptions.withCertificateCheck(CertificateCheck.Skipped)

    private suspend fun <R> listening(block: suspend CoroutineScope.(QuicListener<QuicConnection>) -> R): R =
        coroutineScope {
            connectionScope {
                val listener =
                    bindQuic(Quiche, BindTo.Ephemeral, ALPN, platformTlsConfig(), options().forServer()).orReturn { fail("not bound: $it") }
                val serving = launch { listener.serve { awaitEnd().let { } } }
                try {
                    block(listener)
                } finally {
                    listener.closeAll()
                    serving.join()
                }
            }
        }

    private suspend fun dialOver(
        socket: AnyPeerDatagramChannel,
        dialled: String,
        port: Int,
        timeout: Duration,
    ) = Quiche.connectOver(
        socket,
        SocketAddress(IpAddress(dialled), Port(port)),
        Host("localhost"),
        options(),
        TransportConfig.Default,
        timeout,
    )

    private suspend fun pair(
        client: String,
        dialled: String,
        step: (String) -> Unit,
    ) {
        listening { listener ->
            step("listening")
            val socket = UdpSocket.bind(BindTo.at(IpAddress(client), LocalPort.Ephemeral))
            try {
                val connection = dialOver(socket, dialled, listener.port.number, 5.seconds).getOrElse { fail("no connection: $it") }
                step("connected")
                connection.close().let { }
                step("connectionClosed")
            } finally {
                socket.close()
                step("socketClosed")
            }
        }
        step("listenerClosed")
    }

    @Test
    fun loopbackPairGivesBack() = scenario("loopback") { step -> pair("127.0.0.1", "127.0.0.1", step) }

    /** The pairing's client address on its family's loopback and the address it dials, when the host carries a plain datagram between them. */
    private suspend fun carried(v6: Boolean): Pair<String, String>? {
        val dialled = hostInterfaceAddress(if (v6) "2001:db8::1" else "192.0.2.1") ?: return null
        val client = if (v6) "::1" else "127.0.0.1"
        val server = UdpSocket.bind(BindTo.at(IpAddress(dialled), LocalPort.Ephemeral))
        val sender = UdpSocket.bind(BindTo.at(IpAddress(client), LocalPort.Ephemeral))
        try {
            if (!sender.reaches(
                    UdpSocket.resolve(Host(dialled), Port(server.localAddress.port.number)).getOrElse { error("$it") },
                )
            ) {
                return null
            }
            val got = withTimeoutOrNull(2.seconds) { server.receiveCopied() } as? CopiedReceive.Received ?: return null
            got.datagram.payload.freeIfNeeded()
            server.send(got.datagram.peer, probe())
            val back = withTimeoutOrNull(2.seconds) { sender.receiveCopied() } as? CopiedReceive.Received ?: return null
            back.datagram.payload.freeIfNeeded()
            return client to dialled
        } finally {
            server.close()
            sender.close()
        }
    }

    @Test
    fun interfacePairV4GivesBack() = interfacePair(false)

    @Test
    fun interfacePairV6GivesBack() = interfacePair(true)

    private fun interfacePair(v6: Boolean) =
        scenario("interface-${if (v6) "v6" else "v4"}") { step ->
            val (client, dialled) = carried(v6) ?: return@scenario
            pair(client, dialled, step)
        }

    /**
     * `connectQuic` over a v6 address takes the shared client loop set of its datagram class, and starts that set's loop on
     * first use. A started loop stays parked and keeps its buffers, which is the loop's own memory and not what a connection
     * leaves, so one connect runs before the count begins (a host with a global v6 address reaches this class; a runner without
     * one never does).
     */
    @Test
    fun interfacePairV6ThroughConnectGivesBack() {
        val dialled = recordedBlocking(Dispatchers.IO) { carried(true)?.second } ?: return
        recordedBlocking(Dispatchers.IO) { connectedThroughConnect(dialled) { } }
        scenario("interface-v6-plain-connect") { step -> connectedThroughConnect(dialled, step) }
    }

    private suspend fun connectedThroughConnect(
        dialled: String,
        step: (String) -> Unit,
    ) {
        listening { listener ->
            step("listening")
            connectionScope {
                val connection =
                    connectQuic(Quiche, Dial(dialled, listener.port), ALPN, options()).orReturn { fail("no connection: $it") }
                step("connected")
                connection.close().let { }
                step("connectionClosed")
            }
        }
        step("listenerClosed")
    }

    /** What the client sent is still unread when both ends are gone: the handler of `serve` only waited for the end. */
    @Test
    fun aServedConnectionThatEndsWithUnreadBytesGivesBack() =
        scenario("served-unread") { step ->
            listening { listener ->
                connectionScope {
                    val connection =
                        connectQuic(Quiche, Dial("127.0.0.1", listener.port), ALPN, options()).orReturn { fail("no connection: $it") }
                    val stream = connection.open().getOrElse { fail("no stream: $it") }
                    val bytes =
                        BufferPool.io.allocate(UNREAD.bytes).apply {
                            repeat(UNREAD) { writeByte(1) }
                            resetForRead()
                        }
                    assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes))
                    step("sent")
                    connection.close().let { }
                    step("connectionClosed")
                }
            }
            step("listenerClosed")
        }

    @Test
    fun plainProbeGivesBack() {
        val host = hostInterfaceAddress() ?: return
        scenario("plain-probe") { step ->
            val server = UdpSocket.bind(BindTo.at(IpAddress(host), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            try {
                val reached =
                    sender.reaches(
                        UdpSocket.resolve(Host(host), Port(server.localAddress.port.number)).getOrElse { error("$it") },
                    )
                val got = if (reached) withTimeoutOrNull(5.seconds) { server.receiveCopied() } else null
                (got as? CopiedReceive.Received)?.datagram?.payload?.freeIfNeeded()
                step("received")
            } finally {
                server.close()
                sender.close()
            }
            step("closed")
        }
    }

    @Test
    fun aConnectOverACallersChannelThatTimesOutGivesBack() =
        scenario("lent-timeout") { step ->
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            try {
                val answer = dialOver(socket, "127.0.0.1", silent.localAddress.port.number, 1.seconds)
                step("timedOut=${answer.toString().take(60)}")
            } finally {
                socket.close()
                silent.close()
                awaitChannelFree(socket)
                step("closed")
            }
        }

    @Test
    fun aConnectOverACallersChannelThatIsCancelledGivesBack() =
        scenario("lent-cancelled") { step ->
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            try {
                val dialing = launch { dialOver(socket, "127.0.0.1", silent.localAddress.port.number, 30.seconds) }
                delay(300.milliseconds)
                dialing.cancel()
                dialing.join()
                step("cancelled")
            } finally {
                socket.close()
                silent.close()
                awaitChannelFree(socket)
                step("closed")
            }
        }

    /** Loop work that holds the loop thread where the test says, so what happens meanwhile is queued in a known order. */
    private class HoldLoop(
        private val entered: CountDownLatch,
        private val open: CountDownLatch,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) {
            entered.countDown()
            holdingALoopOnPurpose("the loop is held so the cancel and the socket's close reach it in one pass") {
                open.await(30, TimeUnit.SECONDS)
            }
        }

        override fun gone(end: ConnEnd) = Unit
    }

    /**
     * A connect over a caller's channel, cancelled and then its socket closed while its loop is busy, so both reach the loop
     * in the same pass: the close is handed to quiche, the dead socket ends the connection, and the loop must still serve
     * the ended connection once, or its io is never closed and its pump's slots stay out.
     */
    @Test
    fun aConnectCancelledWhileItsSocketClosesAndItsLoopIsBusyGivesBack() {
        // The loops outlive the check: closing them would end the connection and hide a pump nobody closed.
        val loops = LoopSet(1, clock = realClock, stack = testNetStack)
        try {
            // Started before the count begins: a loop's own memory is not what a connection leaves.
            recordedBlocking {
                val warm = OnSetupLane.run { loops.place(BufferPool.io, quicheApi) as Placement.Placed }
                warm.running.loop.seatGivenBack()
            }
            cancelledWhileBusy(loops)
        } finally {
            loops.close()
        }
    }

    private fun cancelledWhileBusy(loops: LoopSet) =
        scenario("lent-cancelled-socket-closed-loop-busy") { step ->
            val tallies = coroutineContext[Ledgers] ?: fail("the scenario runs under its tallies")
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val entered = CountDownLatch(1)
            val open = CountDownLatch(1)
            try {
                // Not a child of the scenario: a connect whose channel is never let go waits for it (a failure of what this test
                // guards), and the failure must be told as runs out, not as a scope that never ends. It runs under the scenario's
                // tallies, as a child would, so the scenario awaits the connection's release: its runs come back on its loop, after
                // its linger, and only then are they counted.
                val dialing =
                    CoroutineScope(Dispatchers.IO + tallies).launch {
                        connectOverLent(
                            socket,
                            SocketAddress(IpAddress("127.0.0.1"), Port(silent.localAddress.port.number)),
                            Host("localhost"),
                            options(),
                            ConnectDeadline.after(30.seconds, realClock.clocks),
                            BufferPool.io,
                            loops,
                        )
                    }
                // The connection is on its loop and its first flight is out.
                val first = withTimeoutOrNull(10.seconds) { silent.receiveCopied() } as? CopiedReceive.Received ?: fail("no first flight")
                first.datagram.payload.freeIfNeeded()
                // The connection is counted in this scenario's tallies: its release is what the scenario awaits before it counts runs.
                assertEquals(1, tallies.conns.unreleased.value, "the connect ran under the scenario's tallies, so its release is awaited")
                val placed =
                    OnSetupLane.run { loops.place(BufferPool.io, quicheApi) as Placement.Placed }
                placed.running.loop.port
                    .submit(HoldLoop(entered, open))
                assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) }, "the loop was never held")
                // Queued behind the held loop, in this order: the close the cancel hands to quiche, and the socket's end.
                // The cancelled connect does not return until its channel is free (its cleanup waits for the claim to let go), and the
                // claim is let go on the held loop: joining here would wait for the hold's own timeout, so both are issued, then
                // the loop is opened, then the connect is joined. Which of the two the loop sees first is not forced here (no probe of a
                // loop's inbox exists): the test does not fail with the connection's re-serve removed, see the commit message.
                dialing.cancel()
                socket.close()
                step("cancelledAndClosed")
                placed.running.loop.seatGivenBack()
                open.countDown()
                withTimeoutOrNull(HANG_GUARD) { dialing.join() }
            } finally {
                open.countDown()
                silent.close()
                socket.close()
                awaitChannelFree(socket)
                step("closed")
            }
        }

    /** The client never hears the server, so the server's side of the handshake is still open when its listener closes. */
    private class Deaf(
        private val delegate: AnyPeerDatagramChannel,
    ) : AnyPeerDatagramChannel by delegate {
        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = awaitCancellation()
    }

    @Test
    fun aListenerClosedWithAHalfOpenHandshakeGivesBack() =
        scenario("half-open") { step ->
            listening { listener ->
                val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val deaf = Deaf(socket)
                try {
                    val answer = dialOver(deaf, "127.0.0.1", listener.port.number, 1.seconds)
                    step("clientGaveUp=${answer.toString().take(60)}")
                } finally {
                    socket.close()
                    awaitChannelFree(deaf)
                }
                step("socketClosed")
            }
            step("listenerClosed")
        }

    /**
     * A lent channel whose receive ignores a cancel until the test opens [gate]: the pump's receiver cannot end before.
     * [cancelled] completes when the receive was told to stop, which is the pump closing.
     */
    private class HeldReceive(
        private val delegate: AnyPeerDatagramChannel,
        private val gate: CompletableDeferred<Unit>,
        val cancelled: CompletableDeferred<Unit> = CompletableDeferred(),
    ) : AnyPeerDatagramChannel by delegate {
        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            try {
                awaitCancellation()
            } catch (stopped: CancellationException) {
                cancelled.complete(Unit)
                withContext(NonCancellable) { gate.await() }
                throw stopped
            }
        }
    }

    /**
     * The order the scenarios above rely on, forced: a connect over a lent channel fails and its connection is released
     * (its endpoint's ledger) while the pump's receiver, on its own coroutine, is still held. The call is the pump's owner, so it
     * has not returned and the claim and the io's slots are still out; both are back when it returns.
     */
    @Test
    fun aConnectOverReturnsOnlyWhenItsClaimHasLetGo() =
        scenario("lent-held-receive") { step ->
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val gate = CompletableDeferred<Unit>()
            val held = HeldReceive(socket, gate)
            val ledgers = endpointLedgers()
            try {
                val dialing = async { dialOver(held, "127.0.0.1", silent.localAddress.port.number, 1.seconds) }
                held.cancelled.await()
                val released = withTimeoutOrNull(HANG_GUARD) { ledgers.conns.unreleased.first { it == 0 } }
                step("connectionReleased")
                assertTrue(released != null, "the connection was never released")
                assertTrue(!dialing.isCompleted, "the connect returned before the pump's receiver ended")
                assertTrue(LentChannels.claimed.value.any { it === held }, "the claim let go before the pump's receiver ended")
                assertTrue(out() > 0, "the io's slots were back before the pump's receiver ended")
                gate.complete(Unit)
                dialing.await()
                assertTrue(LentChannels.claimed.value.none { it === held }, "the connect returned with its claim held")
            } finally {
                gate.complete(Unit)
                socket.close()
                silent.close()
                awaitChannelFree(held)
                step("closed")
            }
        }

    /**
     * A connect over a caller's channel that timed out frees the channel before it returns, even while the pump's receiver
     * is slow to end: the retry on the same channel is never answered InUse. The gate opens once the connect is over the
     * receive being told to stop, so the call returns only after it.
     */
    @Test
    fun aRetryRightAfterATimedOutConnectOverIsNotRefused() =
        scenario("lent-retry-after-timeout") { step ->
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val gate = CompletableDeferred<Unit>()
            val held = HeldReceive(socket, gate)
            val opener =
                launch {
                    held.cancelled.await()
                    gate.complete(Unit)
                }
            try {
                val first = dialOver(held, "127.0.0.1", silent.localAddress.port.number, 1.seconds)
                step("first=${first.toString().take(60)}")
                assertTrue(LentChannels.claimed.value.none { it === held }, "the first connect returned with its claim held")
                val second = dialOver(held, "127.0.0.1", silent.localAddress.port.number, 1.seconds)
                step("second=${second.toString().take(60)}")
                val refused = second is QuicConnect.Refused && second.refusal == QuicRefusal.InUse.Channel
                assertTrue(!refused, "the retry was refused: $second")
            } finally {
                opener.cancel()
                gate.complete(Unit)
                socket.close()
                silent.close()
                awaitChannelFree(held)
                step("closed")
            }
        }

    /** A connect over a caller's channel that is cancelled has let go of the channel by the time the cancel is complete. */
    @Test
    fun aCancelledConnectOverHasLetGoOfItsChannelWhenItEnds() =
        scenario("lent-cancel-frees") { step ->
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val gate = CompletableDeferred<Unit>()
            val held = HeldReceive(socket, gate)
            val opener =
                launch {
                    held.cancelled.await()
                    gate.complete(Unit)
                }
            try {
                val dialing = launch { dialOver(held, "127.0.0.1", silent.localAddress.port.number, 30.seconds) }
                endpointLedgers().conns.unreleased.first { it > 0 }
                dialing.cancel()
                dialing.join()
                assertTrue(LentChannels.claimed.value.none { it === held }, "the cancelled connect ended with its claim held")
                step("cancelled")
            } finally {
                opener.cancel()
                gate.complete(Unit)
                socket.close()
                silent.close()
                awaitChannelFree(held)
                step("closed")
            }
        }

    /** Sends a probe; false when this host has no path there (Windows refuses loopback to an interface address). */
    private suspend fun AnyPeerDatagramChannel.reaches(to: SocketAddress): Boolean =
        when (val answer = send(to, probe())) {
            DatagramSend.Sent -> true
            DatagramSend.Dropped.Unreachable -> false
            else -> fail("a probe to $to was answered $answer")
        }

    private fun probe() =
        BufferFactory.deterministic().allocate(4.bytes).also {
            it.writeInt(1)
            it.resetForRead()
        }

    private companion object {
        val ALPN = Alpn("test")
        const val UNREAD = 600
        val HANG_GUARD = 30.seconds
    }
}
