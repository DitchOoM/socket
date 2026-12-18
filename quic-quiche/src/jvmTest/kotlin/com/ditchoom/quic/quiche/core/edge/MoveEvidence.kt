package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.NettyQuicEchoServer
import com.ditchoom.quic.quiche.PathDelayRelay
import com.ditchoom.testkit.flight.StateNotes
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.LoopRead
import com.ditchoom.trace.StartedLoop
import com.ditchoom.transport.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a move against Netty through a relay leaves behind when the test fails, in the failure's `state.txt`: the client's
 * connection recording (every datagram it sent and received, its timers and its path steps), its loops' counts and
 * recordings, what the relay did with each datagram, and Netty's own account of its paths, with a timeline of both ends'
 * progress sampled while the test ran. A failure that stalls then names the side that stopped: the one whose datagrams
 * stop in its own recording, the relay that held or dropped them, or the server that sent none.
 *
 * Every time is in milliseconds after [origin] (a [System.nanoTime] reading) except the client's recording's own, which
 * counts from its connection's start: the first datagram the client sent is also the first one the relay queued toward
 * the server, which ties the two clocks.
 */
internal class MoveEvidence(
    private val origin: Long,
    private val server: NettyQuicEchoServer,
    @Volatile var received: () -> Int = { 0 },
) {
    @Volatile
    var relay: PathDelayRelay? = null

    @Volatile
    var client: CoreClient? = null

    @Volatile
    private var frozen = "the test had not failed when this was read\n"
    private val timeline = ConcurrentLinkedQueue<String>()

    init {
        StateNotes.add("the move, as the client, the relay and Netty saw it") { frozen }
    }

    /** Notes in the timeline that [what] happened now. */
    fun mark(what: String) {
        timeline += "+${(System.nanoTime() - origin) / NANOS_PER_MILLI} ms MARK: $what\n"
    }

    private var sampler: Job? = null

    /**
     * Netty's account now, for a failure that names it: each path (address, validation state in words, bytes), every path event with
     * its time, and what the kernel says of Netty's own UDP socket (a datagram that was dropped for a full receive queue is lost for
     * good when it carried a frame QUIC never resends, as a path response is).
     */
    suspend fun netty(): String = withContext(Dispatchers.IO) { server.report(origin) + server.socketReport() }

    /** Starts sampling in [scope]. */
    fun watch(scope: CoroutineScope) {
        sampler = scope.launch { sample() }
    }

    /** Ends the sampling, which would otherwise keep its scope open. */
    fun stop() {
        sampler?.cancel()
    }

    /** Samples the timeline until its coroutine ends: the bytes the client has read, and Netty's counts for each path. */
    private suspend fun sample() {
        while (currentCoroutineContext().isActive) {
            val at = (System.nanoTime() - origin) / NANOS_PER_MILLI
            val netty = withContext(Dispatchers.IO) { server.report(origin, withEvents = false) }
            timeline += "+$at ms the client has read ${received()} bytes\n$netty"
            delay(SAMPLE_EVERY)
        }
    }

    /** Reads everything now, before the connections and the relay are closed, into what the failure writes. */
    suspend fun freeze() {
        val text = StringBuilder()
        text.append("read at +${(System.nanoTime() - origin) / NANOS_PER_MILLI} ms; the client had read ${received()} bytes\n\n")
        text.append("== the client's connection recording (its own clock) ==\n")
        val events = ArrayList<String>()
        val flight =
            client?.let { moved ->
                withTimeoutOrNull(DUMP_WAIT) { moved.connection.dumpFlight(TraceSink { events += it.toString().take(LINE_KEPT) }) }
            }
        text.append("dump: ${flight ?: "no answer within $DUMP_WAIT"}\n")
        events.forEach { text.append(it).append('\n') }
        text.append("\n== the client's loops ==\n")
        for (started in FlightEvidence.kept().filterIsInstance<StartedLoop>()) {
            text.append("loop ${started.name}: ")
            val answer = started.loop.ask()
            val until = System.nanoTime() + LOOP_WAIT.inWholeNanoseconds
            while (answer.read() is LoopRead.Waiting && System.nanoTime() < until) delay(POLL)
            when (val read = answer.read()) {
                is LoopRead.Answered ->
                    text.append("${read.tally}\n").also {
                        read.events.forEach { e ->
                            text.append(e.toString().take(LINE_KEPT)).append('\n')
                        }
                    }
                is LoopRead.Stopped -> text.append("stopped ${read.tally}\n")
                is LoopRead.Waiting -> text.append("did not answer within $LOOP_WAIT: it never reached its next pass\n")
            }
        }
        text.append("\n== the relay ==\n").append(relay?.record(origin) ?: "no relay\n")
        text.append("\n== the client's own account of its paths ==\n")
        val stats = client?.let { moved -> withTimeoutOrNull(DUMP_WAIT) { moved.connection.stats() } }
        text.append(stats?.toString()?.take(STATS_KEPT) ?: "no answer within $DUMP_WAIT").append('\n')
        text.append("\n== Netty, now ==\n").append(netty())
        text.append("\n== both ends' progress while the test ran ==\n")
        timeline.forEach { text.append(it) }
        frozen = text.toString()
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val LINE_KEPT = 400
        const val STATS_KEPT = 3000
        val SAMPLE_EVERY = 200.milliseconds
        val POLL = 5.milliseconds
        val DUMP_WAIT = 3.seconds
        val LOOP_WAIT = 1.seconds
    }
}
