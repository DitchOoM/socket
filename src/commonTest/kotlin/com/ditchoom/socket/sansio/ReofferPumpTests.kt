@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.sansio.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outcome
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.Want
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.TransportKind
import com.ditchoom.socket.allocate
import com.ditchoom.socket.networkCapabilities
import com.ditchoom.socket.runTestNoTimeSkipping
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The pump over a real loopback socket: a machine that left bytes unread while user code decided reads them once the
 * decision's flush runs, though the peer sends nothing more.
 */
class ReofferPumpTests {
    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    @Test
    fun bytesLeftUnreadDuringAUserWaitAreReadOnceItEndsWithNoNewByte() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            // A browser has no sockets: nothing to pump over.
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val serverDone = CompletableDeferred<Unit>()
            val server = ServerSocket.allocate()
            val accepted = server.bind()
            launch(Dispatchers.Default) {
                accepted.collect { client ->
                    launch {
                        try {
                            // The question and what follows it in one write; then silence until the client is done.
                            client.write("?ab".toReadBuffer(), Duration.INFINITE)
                            serverDone.await()
                        } finally {
                            client.close()
                        }
                    }
                }
            }
            val gates = Gates()
            val session = Session(gates, Limits.Default, Reconnect.Never)
            val closed =
                async(Dispatchers.Default) { session.runOn(ClientSocket.transport(server.port(), "127.0.0.1", TransportConfig())) }
            assertEquals("asked", withTimeout(10.seconds) { gates.events.receive() })
            val op = Decide(gates)
            session.reserve(op, { error("full") }, { error("ended $it") }) { op.seq = it }
            check(session.submit(op.seq) == Submit.Queued)
            val got = withTimeoutOrNull(5.seconds) { gates.events.receive() }
            assertEquals("read ab", got, "the bytes after the question are read once it is answered, with no new byte")
            session.close(Duration.ZERO, ResetCode(1))
            withTimeout(10.seconds) { closed.await() }
            serverDone.complete(Unit)
            server.close()
        }

    @Test
    fun aMachineThatAsksForAReofferAtEveryFlushAndReadsNothingEndsTheSessionWithAViolation() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            // A browser has no sockets: nothing to pump over.
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val serverDone = CompletableDeferred<Unit>()
            val server = ServerSocket.allocate()
            val accepted = server.bind()
            launch(Dispatchers.Default) {
                accepted.collect { client ->
                    launch {
                        try {
                            client.write("xyz".toReadBuffer(), Duration.INFINITE)
                            serverDone.await()
                        } finally {
                            client.close()
                        }
                    }
                }
            }
            val flushes = Channel<Unit>(Channel.UNLIMITED)
            val factory =
                object : MachineFactory<Unit> {
                    override fun machine(
                        session: Session<Unit>,
                        link: LinkAttempt<Unit>,
                    ): Machine =
                        object : Machine {
                            override fun onBytes(
                                input: Inlet,
                                mark: Mark,
                                now: Nanos,
                            ): Want = Want.More

                            override fun onFlush(
                                out: Outlet,
                                now: Nanos,
                            ): Next {
                                flushes.trySend(Unit)
                                return Next.Reoffer
                            }

                            override fun onEnd(
                                end: End<*>,
                                now: Nanos,
                            ) = Unit
                        }

                    override fun verdict(end: End<*>): End<Unit> = unitVerdict(end)
                }
            val session = Session(factory, Limits.Default, Reconnect.Never)
            val closed =
                async(Dispatchers.Default) { session.runOn(ClientSocket.transport(server.port(), "127.0.0.1", TransportConfig())) }
            // The second Reoffer with nothing read breaks the Spin rule: the lane ends loudly, it does not spin.
            val last = withTimeout(10.seconds) { closed.await() }.last
            assertIs<End.Failed.Protocol.Violation<*>>(last, "a spin ends the session as a violation, was $last")
            assertIs<ReofferSpin>(last.detail, "the detail names the rule broken: ${last.detail}")
            var count = 0
            while (flushes.tryReceive().isSuccess) count++
            check(count < 100) { "$count flushes: the lane re-offered without progress" }
            serverDone.complete(Unit)
            server.close()
        }
}

/** Builds a [PumpGate] per link; it reports "asked" and "read …" to [events]. */
private class Gates : MachineFactory<Unit> {
    val events = Channel<String>(Channel.UNLIMITED)
    lateinit var current: PumpGate

    override fun machine(
        session: Session<Unit>,
        link: LinkAttempt<Unit>,
    ): Machine = PumpGate(session, events).also { current = it }

    override fun verdict(end: End<*>): End<Unit> = unitVerdict(end)
}

/** As the kit's test gate: a `?` waits on user code ([decide]); what follows is read once it is answered. */
private class PumpGate(
    private val session: Session<Unit>,
    private val events: Channel<String>,
) : Machine {
    private var phase = READING
    private var decided = Seq(-1)

    fun decide(seq: Seq) {
        phase = DECIDED
        decided = seq
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val b = input.bytes
        val read = StringBuilder()
        while (phase != WAITING && b.hasRemaining()) {
            val c = b.readByte().toInt().toChar()
            if (c == '?') {
                phase = WAITING
                events.trySend("asked")
            } else {
                read.append(c)
            }
        }
        if (read.isNotEmpty()) events.trySend("read $read")
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (phase != DECIDED) return Next.Idle
        phase = READING
        check(session.settle(decided, Outcome(0)) == Settle.Settled)
        // The wait ended with bytes left unread: offer them again now rather than with the next ones.
        return Next.Reoffer
    }

    override fun onEnd(
        end: End<*>,
        now: Nanos,
    ) = Unit

    private companion object {
        const val READING = 0
        const val WAITING = 1
        const val DECIDED = 2
    }
}

/** User code's answer to the gate's question, run on the lane. */
private class Decide(
    private val gates: Gates,
) : Op() {
    var seq = Seq(-1)

    override fun run(now: Nanos) = gates.current.decide(seq)

    override fun settled(outcome: Outcome) = Unit

    override fun ended(end: End<*>) = Unit
}
