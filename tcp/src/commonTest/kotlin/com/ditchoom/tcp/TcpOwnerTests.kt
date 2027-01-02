@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Counted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeDrainThrew
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * TCP and TLS on an owner. One test per rule. The ones on real loopback sockets wait for events (a connection accepted, a read's
 * end), never for time, and run on every platform with TCP; the one on the fake network moves a hand clock, so a graceful limit
 * passes exactly when the test says.
 */
class TcpOwnerTests {
    private fun tcp() = tcpAvailable()

    private fun owner(
        config: TransportConfig = TransportConfig.Default.leaked(),
        onThrow: OnThrow = OnThrow.Cut,
    ) = ConnectionScope(CoroutineScope(SupervisorJob()), config, onThrow)

    /** How [peer]'s reads end: what the connection the owner ended did to the wire. */
    private suspend fun endOf(peer: TcpConnection): End =
        peer
            .read(
                Deadline.Within(10.seconds),
            ) { }
            .fold({ fail("the peer read $it, not an end") }, { it as? End ?: fail("not an end: $it") })

    /** A server on [owner] whose handler hands over the accepted connection and waits, and a plain client of it. */
    private class Pair(
        val server: TcpListener,
        val accepted: CompletableDeferred<TcpConnection>,
        val peer: TcpConnection,
        val serving: Job,
    )

    private suspend fun CoroutineScope.pairOn(
        owner: ConnectionScope,
        serverConfig: TransportConfig = TransportConfig.Default.leaked(),
        clientConfig: TransportConfig = TransportConfig.Default.leaked(),
        onThrow: OnThrow = OnThrow.Cut,
        handler: suspend TcpConnection.() -> Unit = { awaitCancellation() },
    ): Pair {
        val server =
            owner
                .bindTcp(
                    BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral),
                    ServerTls.Plaintext,
                    config = serverConfig,
                ).orReturn {
                    fail("not bound: $it")
                }
        val accepted = CompletableDeferred<TcpConnection>()
        val group = owner.group(onThrow = onThrow)
        val serving =
            launch(Dispatchers.Default) {
                server.serve(group = { group }) {
                    accepted.complete(this)
                    handler()
                }
            }
        val peer =
            TcpConnection.connect(Dial(LOOPBACK_V4, server.port), ClientTls.Plaintext, config = clientConfig).orReturn {
                fail("not connected: $it")
            }
        withTimeout(10.seconds) { accepted.await() }
        return Pair(server, accepted, peer, serving)
    }

    // ---- graceful and immediate -----------------------------------------------------------------------------------

    @Test
    fun aGracefulShutdownEndsAConnectionWithAFinAndTheReportIsClean() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val owner = owner()
            val pair = pairOn(owner)
            val report = owner.shutdown(Shutdown.Graceful(10.seconds))
            assertEquals(End.PeerFinished, endOf(pair.peer), "a graceful end is a FIN, not a reset")
            // Clean (the leaf is the engine's sight: the close contract pins it per engine), or, where the kernel's queue still held the last bytes, entries that owe nothing.
            val noneLeft =
                report is ShutdownReport.Clean ||
                    (report as ShutdownReport.Incomplete).unfinished.all { (it as TcpUnfinished).notSent.inWholeBytes == 0L }
            assertTrue(noneLeft, "nothing was left undelivered: $report")
            pair.serving.cancelAndJoin()
            pair.peer.closeInBackground()
        }

    @Test
    fun anImmediateShutdownResetsAConnectionAndSaysWhatItCannotSee() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val owner = owner()
            val pair = pairOn(owner)
            val report = owner.shutdown(Shutdown.Immediate)
            val end = endOf(pair.peer)
            assertTrue(end is End.PeerReset, "an immediate end is a reset, the peer saw $end")
            // Where the system shows no ack counter (JVM, Android, Node) the connection is counted as unseen; never a guess.
            if (report is ShutdownReport.Incomplete) assertEquals(0, report.unfinished.size, "nothing was owed: $report")
            pair.serving.cancelAndJoin()
            pair.peer.closeInBackground()
        }

    // ---- a throw ---------------------------------------------------------------------------------------------------

    @Test
    fun aHandlerThatThrowsResetsItsConnection() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val owner = owner()
            val server =
                owner
                    .bindTcp(
                        BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral),
                        ServerTls.Plaintext,
                        config = TransportConfig.Default.leaked(),
                    ).orReturn {
                        fail("not bound: $it")
                    }
            val clients = ClientsHold()
            val serving =
                launch(Dispatchers.Default) {
                    server.serve {
                        clients.awaitAClient()
                        throw IllegalStateException("the handler's own")
                    }
                }
            val peer =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, server.port),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked(),
                    ).orReturn { fail("not connected: $it") }
            clients.holds()
            val end = endOf(peer)
            assertTrue(end is End.PeerReset, "a throw is a reset, the peer saw $end")
            peer.closeInBackground()
            serving.cancelAndJoin()
            owner.shutdown(Shutdown.Immediate)
        }

    @Test
    fun aThrowFromOnDrainIsToldNamingTheConnectionAndItsGoodbyeStillFollowsUnderCut() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val told = CompletableDeferred<ScopeDrainThrew>()
            val config = TransportConfig.Default.leaked().observe(Scopes.Info, Observer { if (it is ScopeDrainThrew) told.complete(it) })
            val owner = owner(config, OnThrow.Cut)
            val server =
                owner
                    .bindTcp(
                        BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral),
                        ServerTls.Plaintext,
                        config = config,
                    ).orReturn {
                        fail("not bound: $it")
                    }
            val accepted = CompletableDeferred<TcpConnection>()
            val serving =
                launch(Dispatchers.Default) {
                    server.serve(onDrain = { throw IllegalStateException("the drain's own") }) {
                        accepted.complete(this)
                        awaitCancellation()
                    }
                }
            val peer =
                TcpConnection.connect(Dial(LOOPBACK_V4, server.port), ClientTls.Plaintext, config = config).orReturn {
                    fail("not connected: $it")
                }
            val connection = withTimeout(10.seconds) { accepted.await() }
            owner.drain(over = 1.seconds)
            val fact = withTimeout(10.seconds) { told.await() }
            assertEquals("the drain's own", fact.cause.message, "the throw is told with its cause")
            assertEquals(connection.linkName(), fact.item, "and names the connection it ran on")
            assertEquals(End.PeerFinished, endOf(peer), "the goodbye is a FIN, not the reset a throw under Cut would be")
            peer.closeInBackground()
            serving.cancelAndJoin()
            owner.shutdown(Shutdown.Immediate)
        }

    @Test
    fun aHandlerThatThrowsUnderFinishEndsItsConnectionGracefully() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val owner = owner()
            val server =
                owner
                    .bindTcp(
                        BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral),
                        ServerTls.Plaintext,
                        config = TransportConfig.Default.leaked(),
                    ).orReturn {
                        fail("not bound: $it")
                    }
            val serving =
                launch(Dispatchers.Default) {
                    server.serve(group = { owner.group(onThrow = OnThrow.Finish) }) { throw IllegalStateException("the handler's own") }
                }
            val peer =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, server.port),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked(),
                    ).orReturn { fail("not connected: $it") }
            assertEquals(End.PeerFinished, endOf(peer), "Finish closes gracefully")
            peer.closeInBackground()
            serving.cancelAndJoin()
            owner.shutdown(Shutdown.Immediate)
        }

    // ---- stopAccepting ---------------------------------------------------------------------------------------------

    @Test
    fun stopAcceptingKeepsTheConnectionsItAlreadyHas() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val owner = owner()
            val pair =
                pairOn(owner, handler = {
                    val line = readString(deadline = 10.seconds)
                    write { writeText(line) }.orThrow()
                    awaitCancellation()
                })
            pair.server.stopAccepting()
            // The connection the server had goes on, after the server stopped.
            pair.peer.write { writeText("still here") }.orThrow()
            assertEquals("still here", pair.peer.readString(deadline = 10.seconds))
            // A new one is refused: nothing listens.
            TcpConnection
                .connect(
                    Dial(LOOPBACK_V4, pair.server.port),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                ).fold({ it.abort().let { fail("connected to a server that stopped accepting") } }, { Unit })
            pair.serving.cancelAndJoin()
            pair.peer.closeInBackground()
            owner.shutdown(Shutdown.Immediate)
        }

    // ---- TLS -------------------------------------------------------------------------------------------------------

    private suspend fun CoroutineScope.tlsPairOn(owner: ConnectionScope): Pair? {
        val bound =
            owner.bindTcp(
                BindTo.at(IpAddress(LOOPBACK_V4), LocalPort.Ephemeral),
                testServerTls(),
                config = TransportConfig.Default.leaked(),
            )
        val server =
            bound.fold({ it }, { why ->
                val reason = (why as? NotBound.BadSetup.TlsSetup)?.fault
                if (reason == TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported)) {
                    recordSkip(
                        TcpOwnerTests::class,
                        SkipReason.TransportUnavailable("TCP server TLS is not implemented on this platform yet: $why"),
                        gate = SkipGate.HostCannotProvideIt("server TLS"),
                    )
                    return null
                }
                fail("not bound: $why")
            })
        val accepted = CompletableDeferred<TcpConnection>()
        val serving =
            launch(Dispatchers.Default) {
                server.serve {
                    accepted.complete(this)
                    awaitCancellation()
                }
            }
        val client =
            TcpConfig.client(
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(10.seconds),
                tls = TlsConfig.Insecure,
            )
        val peer = TcpConnection.connect(Dial(LOOPBACK_V4, server.port), client).orReturn { fail("not connected: $it") }
        withTimeout(10.seconds) { accepted.await() }
        return Pair(server, accepted, peer, serving)
    }

    @Test
    fun tlsSaysCloseNotifyOnAGracefulEndOnly() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val graceful = owner()
            val first = tlsPairOn(graceful) ?: return@runTestNoTimeSkipping
            graceful.shutdown(Shutdown.Graceful(10.seconds))
            // close_notify, then the FIN: the peer's read ends in order, as a finished stream and not as a cut one.
            assertEquals(End.PeerFinished, endOf(first.peer), "a graceful end says close_notify first")
            first.serving.cancelAndJoin()
            first.peer.closeInBackground()

            val cut = owner()
            val second = tlsPairOn(cut) ?: return@runTestNoTimeSkipping
            val cutReport = cut.shutdown(Shutdown.Immediate)
            val end = endOf(second.peer)
            second.serving.cancelAndJoin()
            second.peer.closeInBackground()
            val line = "the peer saw $end, the report was $cutReport"
            assertNotEquals(End.PeerFinished, end, "an immediate end is a cut: no close_notify, $line")
        }

    // ---- the report, per connection, on the fake network and a hand clock -------------------------------------------

    internal class Blob(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    /** A connection whose goodbye never finishes on its own: its graceful close waits on [gate], which the test never opens. */
    internal class StuckGoodbye(
        val inner: FakeTcpConnection,
        private val gate: CompletableDeferred<Unit>,
    ) : TcpEngine by inner {
        /** Sends that never complete: what is written to this connection stays owed, as on a peer that stopped reading. */
        override val scopedSends: ChunkedSends = ScopedSends { _, _ -> awaitCancellation() }

        /** Completes when the goodbye was asked for: from then on the owner's limit for this connection is armed. */
        val closeAsked = CompletableDeferred<Unit>()

        override suspend fun close() {
            closeAsked.complete(Unit)
            gate.await()
            inner.close()
        }
    }

    @Test
    fun theReportCountsWhatEachConnectionOwedWhenItsGracefulLimitPassed() =
        runTest {
            val net = FakeNetwork(this)
            val clock = HandClock()
            val config = clock.config().leaked()
            net.host("owned.test") {
                launch {
                    val server =
                        net
                            .bindTcp(
                                standalone,
                                BindTo.anyAddress(Port(7000)),
                                ServerTls.Plaintext,
                                config = TransportConfig.Default.leaked(),
                            ).orReturn { fail("not bound: $it") }
                    server.serve { awaitCancellation() }
                }
            }
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
            val gate = CompletableDeferred<Unit>()

            suspend fun open(): StuckGoodbye {
                val dialed =
                    net
                        .connect(
                            Dial("owned.test", 7000),
                            ClientTls.Plaintext,
                            config = config,
                        ).orReturn { fail("no connection: $it") }
                val stuck = StuckGoodbye(dialed.engine as FakeTcpConnection, gate)
                owner.holding(stuck.asTestConnection(), OnThrow.Cut).orReturn { fail("not held: $it") }
                return stuck
            }
            val small = open()
            val large = open()
            val idle = open()
            // Sends never complete: what each connection was given to write stays owed.
            backgroundScope.launch {
                small.queue(1, Blob(1_000))
                large.queue(2, Blob(4_000))
                large.queue(3, Blob(4_000))
            }
            runCurrent()

            val report = async { owner.shutdown(Shutdown.Graceful(5.seconds)) }
            // Each goodbye was asked for: the limit the clock is about to pass is armed.
            for (one in listOf(small, large, idle)) one.closeAsked.await()
            assertTrue(!report.isCompleted, "the goodbyes are stuck: the shutdown waits for its limit")
            clock.advance(5.seconds)
            val incomplete = assertIs<ShutdownReport.Incomplete>(report.await())
            val counts = incomplete.unfinished.map { assertIs<TcpUnfinished>(it) }
            assertEquals(2, counts.size, "the connection with nothing owed is not listed: $incomplete")
            assertEquals(setOf(1_000L, 8_000L), counts.map { it.notSent.inWholeBytes }.toSet(), "each connection's own count")
            for (one in counts) {
                assertSame(UnfinishedWhy.LimitReached, one.why)
                assertEquals(0L, assertIs<Counted.Known>(one.sentNoAck, "the fake knows what its peer took").bytes.inWholeBytes)
            }
        }
}
