@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp.sansio

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ReofferSpin
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.CallBuilder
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
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.Want
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TransportKind
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.bindLoopback
import com.ditchoom.tcp.networkCapabilities
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.tcp.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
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
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            launch(Dispatchers.Default) {
                accepted.collect { client ->
                    launch {
                        try {
                            // The question and what follows it in one write; then silence until the client is done.
                            client.writeAvailable("?ab".toReadBuffer(), Duration.INFINITE)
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
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            assertEquals("asked", withTimeout(10.seconds) { gates.events.receive() })
            val op = Decide(gates)
            session.reserve(op, { error("full") }, { error("ended $it") }) { op.seq = it }
            check(session.submit(op.seq) == Submit.Queued)
            val got = withTimeoutOrNull(5.seconds) { gates.events.receive() }
            assertEquals("read ab", got, "the bytes after the question are read once it is answered, with no new byte")
            session.close(Duration.ZERO, RawCode(1))
            withTimeout(10.seconds) { closed.await() }
            serverDone.complete(Unit)
            server.close()
        }

    @Test
    fun aMachineThatAsksForAReofferAtEveryFlushAndReadsNothingEndsTheSessionWithAViolation() =
        aReofferSpinEndsTheSession(serverWritesAfterTheSessionEnded = false)

    // The interleaving a phone showed one run in six: the lane has ended and closed its socket before the server writes.
    @Test
    fun aReofferSpinEndsTheSessionWithAViolationThoughThePeerWritesOnlyAfterTheClientEnded() =
        aReofferSpinEndsTheSession(serverWritesAfterTheSessionEnded = true)

    private fun aReofferSpinEndsTheSession(serverWritesAfterTheSessionEnded: Boolean) =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            // A browser has no sockets: nothing to pump over.
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val serverDone = CompletableDeferred<Unit>()
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            // The violation ends the lane within two flushes, so the client can be closed before the server's write runs:
            // that write meets a reset, which is an outcome of this scenario, not a failure of it.
            val sessionEnded = if (serverWritesAfterTheSessionEnded) CompletableDeferred<Unit>() else null
            launch(Dispatchers.Default) {
                accepted.collect { client ->
                    launch {
                        try {
                            sessionEnded?.await()
                            try {
                                client.writeAvailable("xyz".toReadBuffer(), Duration.INFINITE)
                            } catch (thrown: TransportException) {
                                if (thrown.failure !is TransportFailure.Closed) throw thrown
                                // The client ended first.
                            }
                            serverDone.await()
                        } finally {
                            client.close()
                        }
                    }
                }
            }
            val flushes = Channel<Unit>(Channel.UNLIMITED)
            val factory =
                object : MachineFactory {
                    override fun machine(
                        session: Session,
                        link: LinkAttempt,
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
                                end: Failure,
                                now: Nanos,
                            ) = Unit
                        }

                    override fun verdict(end: Failure): Failure = end
                }
            val session = Session(factory, Limits.Default, Reconnect.Never)
            val closed =
                async(
                    Dispatchers.Default,
                ) { session.runOn(TcpConnection.transport(Dial("127.0.0.1", server.port()), TransportConfig.Default.leaked())) }
            // The second Reoffer with nothing read breaks the Spin rule: the lane ends loudly, it does not spin.
            val last = withTimeout(10.seconds) { closed.await() }.last
            sessionEnded?.complete(Unit)
            assertIs<End.Violated>(last, "a spin ends the session as a violation, was $last")
            assertIs<ReofferSpin>(last, "the end names the rule broken: $last")
            var count = 0
            while (flushes.tryReceive().isSuccess) count++
            check(count < 100) { "$count flushes: the lane re-offered without progress" }
            serverDone.complete(Unit)
            server.close()
        }
}

/** Builds a [PumpGate] per link; it reports "asked" and "read …" to [events]. */
private class Gates : MachineFactory {
    val events = Channel<String>(Channel.UNLIMITED)
    lateinit var current: PumpGate

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = PumpGate(session, events).also { current = it }

    override fun verdict(end: Failure): Failure = end
}

/** As the kit's test gate: a `?` waits on user code ([decide]); what follows is read once it is answered. */
private class PumpGate(
    private val session: Session,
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
        check(session.settle(decided, OpResult(0)) == Settle.Settled)
        // The wait ended with bytes left unread: offer them again now rather than with the next ones.
        return Next.Reoffer
    }

    override fun onEnd(
        end: Failure,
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
    override fun save(into: CallBuilder) = Unit

    var seq = Seq(-1)

    override fun run(now: Nanos) = gates.current.decide(seq)

    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}
