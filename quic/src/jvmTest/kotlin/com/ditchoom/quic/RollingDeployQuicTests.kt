@file:OptIn(
    InternalQuicApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    ExperimentalAtomicApi::class,
)

package com.ditchoom.quic

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeItemEnded
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A rolling deploy of a raw QUIC server, as a sample: the listener's connections are spread over two groups (`serve(group = ...)`),
 * the server stops accepting, and each group drains over a window. Every connection's `onDrain` (our own "please move") runs right
 * before its graceful end, one start per slice of the window, and the report of the group names the connection that did not
 * finish. The order is read off a log and a clock the test moves by hand: nothing sleeps.
 */
class RollingDeployQuicTests {
    /** A clock that moves only when the test moves it; a sleeper wakes exactly when [advance] passes its time, on any thread. */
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

        fun config(): TransportConfig = TransportConfig.Default.withClocks(Clocks(this, Clocks.System.wall))
    }

    /** What happened, in order, from any thread; a test waits for an entry by its name, never for a time. */
    private class EventLog {
        private val entries = CopyOnWriteArrayList<String>()
        private val happened = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        operator fun plusAssign(entry: String) {
            entries += entry
            happened.computeIfAbsent(entry) { CompletableDeferred() }.complete(Unit)
        }

        operator fun contains(entry: String) = entry in entries

        fun indexOf(entry: String) = entries.indexOf(entry)

        suspend fun await(entry: String) = happened.computeIfAbsent(entry) { CompletableDeferred() }.await()

        override fun toString() = entries.toString()
    }

    private val log = EventLog()

    /**
     * A connection the owner can close. Its graceful close waits for [finish]; a stuck one never gets it, so the owner's limit cuts
     * it, and its immediate close answers what it left: two datagrams it never sent.
     */
    private inner class HeldConnection(
        val name: String,
        private val scope: CoroutineScope,
    ) {
        val finish = CompletableDeferred<Unit>()
        private var onEnded: (() -> Unit)? = null

        val connection: QuicConnection =
            Proxy.newProxyInstance(QuicConnection::class.java.classLoader, arrayOf(QuicConnection::class.java)) { self, method, args ->
                when (method.name) {
                    "closeAs" -> {
                        val how = args[0] as Shutdown
                        log += "close:$name:${how::class.simpleName}"
                        @Suppress("UNCHECKED_CAST")
                        val answer = args.last() as Continuation<Any?>
                        when (how) {
                            Shutdown.Immediate -> {
                                onEnded?.invoke()
                                val left = QuicUnfinished(Where.Link(name), UnfinishedWhy.LimitReached, emptyList(), datagramsNotSent = 2)
                                shutdownReportOf(listOf(left))
                            }
                            // Runs as the caller's own coroutine: the owner's cancel at its limit ends the wait, as a real close does.
                            is Shutdown.Graceful ->
                                suspend {
                                    finish.await()
                                    log += "ended:$name"
                                    onEnded?.invoke()
                                    ShutdownReport.Clean.Confirmed
                                }.startCoroutineUninterceptedOrReturn(answer)
                        }
                    }
                    "onEnded" -> {
                        @Suppress("UNCHECKED_CAST")
                        onEnded = args[0] as () -> Unit
                        Unit
                    }
                    "ownedWith" -> Unit
                    "toString" -> name
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args[0]
                    else -> error("not expected: ${method.name}")
                }
            } as QuicConnection
    }

    /** A bound listener whose `serve` runs the handler for every offered connection and returns when they all returned. */
    private fun listener(
        offered: List<QuicConnection>,
        scope: CoroutineScope,
    ): QuicListener<QuicConnection> =
        Proxy.newProxyInstance(QuicListener::class.java.classLoader, arrayOf(QuicListener::class.java)) { self, method, args ->
            when (method.name) {
                "getPort" -> 4433
                "serve" -> {
                    @Suppress("UNCHECKED_CAST")
                    val handler = args[2] as suspend QuicConnection.() -> Unit

                    @Suppress("UNCHECKED_CAST")
                    val answer = args.last() as Continuation<Any?>
                    suspend {
                        // One at a time, in the offered order: the next is accepted once the previous one's handler runs.
                        val running =
                            offered.map { connection ->
                                scope.launch { connection.handler() }.also { log.await("handling:$connection") }
                            }
                        running.forEach { it.join() }
                    }.startCoroutineUninterceptedOrReturn(answer)
                }
                "stopAccepting" -> Unit.also { log += "stopAccepting" }
                "closeAll", "close" -> ShutdownReport.Clean.Confirmed.also { log += "closeAll" }
                "toString" -> "a held listener"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                else -> error("not expected: ${method.name}")
            }
        } as QuicListener<QuicConnection>

    @Test
    fun twoGroupsDrainOverAWindowEachConnectionIsToldToMoveRightBeforeItsEndAndTheReportNamesTheOneThatDidNotFinish() =
        recordedTest {
            val clock = HandClock()
            // The owner tells each connection's end as it is done: the clock moves only after that, so no limit passes under a goodbye in flight.
            val ended = Channel<ScopeItemEnded>(Channel.UNLIMITED)
            val config = clock.config().observe(Scopes.Info, Observer { if (it is ScopeItemEnded) ended.trySend(it) })
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val scope = CoroutineScope(Job())
            val held = (0..3).map { HeldConnection("c$it", scope) }
            val east = owner.group()
            val west = owner.group()
            val bound = owner.listenedOn(listener(held.map { it.connection }, scope), OnThrow.Cut).getOrElse { error("$it") }
            // Accepted connections alternate between the two groups: even numbers east, odd west.
            val serving =
                launch {
                    bound.serve(
                        group = { arrival -> if (arrival.number % 2L == 0L) east else west },
                        onDrain = { log += "moved:$this" },
                    ) {
                        log += "handling:$this"
                        awaitCancellation()
                    }
                }
            held.forEach { log.await("handling:${it.name}") }

            bound.stopAccepting()
            assertFalse(held.any { "moved:${it.name}" in log }, "stopping accepting moves nobody: $log")

            // Each group's window is 20 s over its two connections: one starts at 0 s, the other at 10 s, each with 5 s to finish.
            val eastReport = async { east.drain(over = 20.seconds, each = Shutdown.Graceful(5.seconds)) }
            val westReport = async { west.drain(over = 20.seconds, each = Shutdown.Graceful(5.seconds)) }
            listOf("c0", "c1").forEach { log.await("close:$it:Graceful") }
            for (name in listOf("c0", "c1")) {
                assertTrue(log.indexOf("moved:$name") in 0 until log.indexOf("close:$name:Graceful"), "moved right before its end: $log")
            }
            assertFalse("moved:c2" in log || "moved:c3" in log, "the later connections wait for their slice: $log")
            assertSame(ScopeEnd.Drained, assertNotNull(east.refusal(), "opens on a draining group are refused from its first moment").by)

            // The first two finish; the window moves on; the second two are told.
            held[0].finish.complete(Unit)
            held[1].finish.complete(Unit)
            repeat(2) { ended.receive() }
            clock.advance(10.seconds)
            listOf("c2", "c3").forEach { log.await("close:$it:Graceful") }
            for (name in listOf("c2", "c3")) {
                assertTrue(log.indexOf("moved:$name") in 0 until log.indexOf("close:$name:Graceful"), "moved right before its end: $log")
            }
            // c2 leaves in time; c3 never does: its own limit passes and it is cut.
            held[2].finish.complete(Unit)
            log.await("ended:c2")
            assertSame(ShutdownReport.Clean.Confirmed, eastReport.await(), "east finished everything")
            clock.advance(5.seconds)

            val incomplete = assertIs<ShutdownReport.Incomplete>(westReport.await())
            val left = assertIs<QuicUnfinished>(incomplete.unfinished.single(), "only c3 did not finish")
            assertSame(UnfinishedWhy.LimitReached, left.why)
            assertEquals(2, left.datagramsNotSent)
            assertTrue("close:c3:Immediate" in log, "the limit cut c3: $log")
            serving.cancel()
            scope.cancel()
            owner.shutdown(Shutdown.Immediate)
        }
}
