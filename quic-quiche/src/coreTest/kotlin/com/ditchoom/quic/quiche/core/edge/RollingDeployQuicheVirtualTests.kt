@file:OptIn(
    InternalQuicApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.listenedOn
import com.ditchoom.quic.openStream
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeDrainThrew
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A rolling deploy over real quiche on a virtual clock: the two ends of one pair are the listener's two connections, spread over
 * two groups (`serve(group = ...)`) and drained. The server end's `onDrain` throws: the observer is told, and its goodbye follows.
 * The client end has written a stream nobody acknowledged: its own limit passes on the config's clock and the group's report
 * names it with `LimitReached`. The order is the test's: the owner's ending work runs on the loop the pair's passes step.
 */
class RollingDeployQuicheVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(120.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
            incomingStreams = IncomingStreams.Accept(),
        )

    /** A clock that moves only when the test moves it; a sleeper wakes exactly when [advance] passes its time. */
    private class HandClock : Clock {
        private class Sleeper(
            val at: Long,
            val wake: CompletableDeferred<Unit> = CompletableDeferred(),
        )

        private val time = AtomicLong(0L)
        private val sleepers = AtomicReference<List<Sleeper>>(emptyList())

        override fun now(): Nanos = Nanos(time.load())

        override suspend fun sleepUntil(time: Nanos) {
            if (time.raw <= this.time.load()) return
            val sleeper = Sleeper(time.raw)
            while (true) {
                val seen = sleepers.load()
                if (sleepers.compareAndSet(seen, seen + sleeper)) break
            }
            if (time.raw <= this.time.load()) sleeper.wake.complete(Unit)
            sleeper.wake.await()
        }

        fun advance(by: Duration) {
            val now = time.addAndFetch(by.inWholeNanoseconds)
            while (true) {
                val seen = sleepers.load()
                val (due, rest) = seen.partition { it.at <= now }
                if (sleepers.compareAndSet(seen, rest)) {
                    due.forEach { it.wake.complete(Unit) }
                    return
                }
            }
        }
    }

    /** A listener that offers the connections it was given, and serves until they all returned. */
    private class Offered(
        private val offered: List<QuicConnection>,
    ) : QuicListener {
        override val port: Port get() = Port(4433)

        override suspend fun accept(): QuicAccept = QuicAccept.Closed

        override suspend fun serve(
            group: (com.ditchoom.quic.QuicArrival) -> ConnectionScope,
            onDrain: suspend QuicConnection.() -> Unit,
            handler: suspend QuicConnection.() -> Unit,
        ) = coroutineScope { offered.forEach { connection -> launch { connection.handler() } } }

        override suspend fun stopAccepting() = Unit

        override suspend fun closeAll() = Unit
    }

    @Test
    fun twoGroupsDrainTheServerEndsThrowIsToldItsGoodbyeFollowsAndTheClientEndsUnacknowledgedStreamIsLimitReached() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val clock = HandClock()
            // Observers are told on their own worker, after the fact, never by the time the report is read. This one is held until
            // the test lets it go, so the report is always read first, and the throw is awaited, not looked for.
            val observerMayGo = CompletableDeferred<Unit>()
            val drainThrew = CompletableDeferred<ScopeDrainThrew>()
            val drainThrowsTold = AtomicInt(0)
            val config =
                TransportConfig.Default
                    .withClocks(Clocks(clock, Clocks.System.wall))
                    .withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
                    .observe(
                        Scopes.Info,
                        Observer {
                            if (it is ScopeDrainThrew) {
                                runBlocking { observerMayGo.await() }
                                drainThrowsTold.incrementAndFetch()
                                drainThrew.complete(it)
                            }
                        },
                    )
            val owner = ConnectionScope(this, config)
            val east = owner.group()
            val west = owner.group()
            val listener = owner.listenedOn(Offered(listOf(server, client)), OnThrow.Cut).getOrElse { error("$it") }
            val moved = ArrayList<String>()
            val handling = ArrayList<String>()
            val serving =
                launch {
                    listener.serve(
                        group = { arrival -> if (arrival.number == 0L) east else west },
                        onDrain = {
                            moved += if (this === server) "server" else "client"
                            if (this === server) throw IllegalStateException("the server's own")
                        },
                    ) {
                        handling += if (this === server) "server" else "client"
                        awaitCancellation()
                    }
                }
            pair.runUntil { handling.size == 2 }

            // The server's acknowledgements are held: what the client writes is never acknowledged.
            pair.hold(End.Server)
            var written = false
            launch {
                val stream = client.openStream().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                written = true
            }
            pair.runUntil { written }
            pair.runFor(pair.oneWay * 4)

            val eastReport = async { east.drain(over = 2.seconds, each = Shutdown.Graceful(5.seconds)) }
            val westReport = async { west.drain(over = 2.seconds, each = Shutdown.Graceful(5.seconds)) }
            pair.runUntil { eastReport.isCompleted }
            assertSame(ShutdownReport.Clean, eastReport.await(), "the server end said goodbye in time")
            assertEquals(listOf("server"), moved.filter { it == "server" }, "the server end was told to move once")
            observerMayGo.complete(Unit)
            val threw = drainThrew.await()
            assertEquals("the server's own", threw.cause.message, "the throw is told with its cause")
            assertTrue(!westReport.isCompleted, "the client end still waits for what nobody acknowledged")

            clock.advance(5.seconds)
            pair.runUntil { westReport.isCompleted }
            val incomplete = assertIs<ShutdownReport.Incomplete>(westReport.await())
            val left = assertIs<QuicUnfinished>(incomplete.unfinished.single(), "only the client end did not finish")
            assertEquals(UnfinishedWhy.LimitReached, left.why)
            assertEquals(
                PAYLOAD.toLong(),
                left.streams
                    .single()
                    .sentNoAck.inWholeBytes,
                "went out, no ACK covers it",
            )
            serving.cancel()
            owner.shutdown(Shutdown.Immediate)
            assertEquals(1, drainThrowsTold.load(), "the one throw was told once")
        }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 600
    }
}
