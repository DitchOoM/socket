@file:OptIn(InternalQuicApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.address.Port
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What a listener on an owner does when the owner ends, in forced order and with nothing timed: the connections are held by
 * hand, so the order of the ends is read off the log, never off a clock. A graceful end stops accepting first, lets the
 * connections finish, and closes the socket last; an immediate end closes the socket without waiting for any connection.
 * Stopping accepting alone keeps the port and the connections.
 */
class OwnedQuicListenerEndTests {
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

        fun toList(): List<String> = entries.toList()

        override fun toString() = entries.toString()
    }

    private val log = EventLog()

    /** A clock that says what the test last set; nothing sleeps on it. */
    private class SteppedClock : Clock {
        var time = Duration.ZERO

        override fun now(): Nanos = Nanos(time.inWholeNanoseconds)

        override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
    }

    /** A connection the owner can close: its close waits for [finish], and ends it (the owner's slot leaves) once it does. */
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
                        log += "close:$name"
                        @Suppress("UNCHECKED_CAST")
                        val answer = args.last() as Continuation<Any?>
                        scope.launch {
                            finish.await()
                            log += "ended:$name"
                            onEnded?.invoke()
                            answer.resume(ShutdownReport.Clean.Confirmed)
                        }
                        COROUTINE_SUSPENDED
                    }
                    "onEnded" -> {
                        @Suppress("UNCHECKED_CAST")
                        onEnded = args[0] as () -> Unit
                        Unit
                    }
                    "ownedWith" -> Unit
                    "toString" -> "connection $name"
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args[0]
                    else -> error("not expected: ${method.name}")
                }
            } as QuicConnection
    }

    /** A bound listener that hands out [offered] once each and logs what the owner asks of it. */
    private fun listener(offered: List<QuicConnection>): QuicListener<QuicConnection> {
        val queue = ArrayDeque(offered)
        return Proxy.newProxyInstance(QuicListener::class.java.classLoader, arrayOf(QuicListener::class.java)) { self, method, args ->
            when (method.name.substringBefore('-')) {
                // A Port is a value class: its getter is named getPort-<hash> and returns the number itself.
                "getPort" -> 4433
                "accept" -> queue.removeFirstOrNull()?.let { QuicAccept.Accepted(it) } ?: QuicAccept.StoppedAccepting
                "stopAccepting" -> Unit.also { log += "stopAccepting" }
                "closeAll", "close" -> ShutdownReport.Clean.Confirmed.also { log += "closeAll" }
                "toString" -> "a held listener"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                else -> error("not expected: ${method.name}")
            }
        } as QuicListener<QuicConnection>
    }

    @Test
    fun aGracefulEndStopsAcceptingThenLetsTheConnectionsFinishThenClosesTheSocket() =
        recordedTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config = TransportConfig.Default)
            val first = HeldConnection("first", CoroutineScope(Job()))
            val second = HeldConnection("second", CoroutineScope(Job()))
            val bound = owner.listenedOn(listener(listOf(first.connection, second.connection)), OnThrow.Cut).getOrElse { error("$it") }
            assertEquals(Port(4433), bound.port)
            bound.accept(Deadline.UntilClosed)
            bound.accept(Deadline.UntilClosed)

            val report = async { owner.shutdown(Shutdown.Graceful(5.seconds)) }
            listOf("stopAccepting", "close:first", "close:second").forEach { log.await(it) }
            assertTrue("stopAccepting" in log, "the listener stopped taking clients as the end began: $log")
            assertTrue("close:first" in log && "close:second" in log, "both connections were asked to close: $log")
            assertFalse("closeAll" in log, "the socket stays open while a connection is still finishing: $log")

            first.finish.complete(Unit)
            log.await("ended:first")
            assertFalse("closeAll" in log, "one connection is still finishing, so the socket stays open: $log")
            second.finish.complete(Unit)
            log.await("closeAll")

            assertEquals(ShutdownReport.Clean.Confirmed, report.await())
            assertTrue(log.indexOf("stopAccepting") < log.indexOf("ended:first"), "$log")
            assertTrue(
                log.indexOf("ended:first") < log.indexOf("closeAll") && log.indexOf("ended:second") < log.indexOf("closeAll"),
                "$log",
            )
        }

    @Test
    fun anImmediateEndClosesTheSocketWithoutWaitingForAnyConnectionToEnd() =
        recordedTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config = TransportConfig.Default)
            val held = HeldConnection("held", CoroutineScope(Job()))
            val bound = owner.listenedOn(listener(listOf(held.connection)), OnThrow.Cut).getOrElse { error("$it") }
            bound.accept(Deadline.UntilClosed)

            val report = async { owner.shutdown(Shutdown.Immediate) }
            log.await("close:held")
            log.await("closeAll")
            // The connection's close has not finished and never signalled that it ended: the socket closed anyway.
            assertTrue("close:held" in log, "$log")
            assertTrue("closeAll" in log, "an immediate end waits for nobody: $log")
            assertFalse("ended:held" in log, "$log")
            held.finish.complete(Unit)
            report.await()
        }

    /** One limit over the whole call: a connection its ending owner refused uses the wait up, and the next look gets what is left. */
    @Test
    fun aConnectionTheOwnerRefusedGivesTheAcceptNoNewWait() =
        recordedTest {
            val clock = SteppedClock()
            val clocks = Clocks(clock, StoppedWall)
            val owner = ConnectionScope(CoroutineScope(Job()), config = TransportConfig.Default.withClocks(clocks))
            val refused = HeldConnection("refused", CoroutineScope(Job())).also { it.finish.complete(Unit) }
            val waits = CopyOnWriteArrayList<Deadline>()
            val inner =
                object : QuicListener<QuicConnection> by listener(emptyList()) {
                    override suspend fun accept(wait: Deadline): QuicAccept<QuicConnection> {
                        waits += wait
                        if (waits.size > 1) return QuicAccept.DeadlinePassed
                        clock.time = 2.seconds
                        return QuicAccept.Accepted(refused.connection)
                    }
                }
            val bound = owner.listenedOn(inner, OnThrow.Cut).getOrElse { error("$it") }
            owner.shutdown(Shutdown.Immediate)

            assertSame(QuicAccept.DeadlinePassed, bound.accept(Deadline.Within(3.seconds)))
            assertEquals(listOf<Deadline>(Deadline.Within(3.seconds), Deadline.Within(1.seconds)), waits.toList())
            assertTrue("close:refused" in log, "the connection nobody took is closed: $log")
        }

    @Test
    fun stoppingAcceptingRefusesNewClientsAndKeepsThePortAndTheConnectionsItHas() =
        recordedTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config = TransportConfig.Default)
            val held = HeldConnection("held", CoroutineScope(Job()))
            val bound = owner.listenedOn(listener(listOf(held.connection)), OnThrow.Cut).getOrElse { error("$it") }
            assertTrue(bound.accept(Deadline.UntilClosed) is QuicAccept.Accepted)

            bound.stopAccepting()

            assertEquals(listOf("stopAccepting"), log.toList(), "nothing else happened: no connection closed, the socket stayed bound")
            assertEquals(Port(4433), bound.port, "the port is still the listener's")
            assertSame(QuicAccept.StoppedAccepting, bound.accept(Deadline.UntilClosed), "a new client is not accepted")
            held.finish.complete(Unit)
            owner.shutdown(Shutdown.Immediate)
        }

    private object StoppedWall : kotlin.time.Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(0)
    }
}
