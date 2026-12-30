package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.core.testing.CoreTestRules
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.time.WakeState
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.nanoseconds

/** One datagram of [bytes] a flow's client put on the wire at [at]. */
internal class OnWire(
    val at: Long,
    val bytes: Int,
)

/**
 * Real quiche pairs whose uploads share one line of a known rate behind a queue of a known size, all on one virtual clock. Each client
 * is paced by the core's own [Pacer], as its loop paces it: a datagram due later than the allowance holds the sending, a wait for a
 * hold ends [Flow.late] after its time, and a datagram that arrives runs the client [Flow.arrivalsLate] after that. Nothing else runs it, least of all what the other flows do.
 */
internal class PacedFlows(
    private val oneWay: Duration,
    var bytesPerSecond: Long,
    /** What waits for the line at most; a datagram that finds the queue full is lost. */
    private val queueBytes: Long = Long.MAX_VALUE,
) {
    inner class Flow(
        val pair: QuichePairByHand,
        val late: Duration,
        /** How long after a datagram's arrival the client runs for it: a host whose every wake is late, not its timers alone. */
        val arrivalsLate: Duration = ZERO,
    ) {
        private val pacer = Pacer(CoreTestRules.pacing as PacingRule.ByQuiche, ClockVerdict.Pinned)
        private val stream = QuicStreamId(0)
        val sent = ArrayList<OnWire>()
        var got = 0L
            private set
        var lost = 0
            private set

        /** When the client runs next without an arrival, or [Long.MAX_VALUE] while no wait is timed. */
        var wakes = Long.MAX_VALUE
            private set

        /** Until when nothing runs the client: what arrives waits. */
        var heldUntil = Long.MIN_VALUE

        private fun now(): Long = pair.nowNanos(pair.client)

        /** The client's turn: fills the stream, then writes what its pacer lets out. */
        fun turn(at: Long) {
            while (pair.streamSend(pair.client, stream, CHUNK, fin = false) > 0) Unit
            wakes = Long.MAX_VALUE
            if (pacer.state(Nanos(now())) == PaceState.Free) {
                while (true) {
                    val one = pair.sendOne(pair.client) as? QuichePairByHand.Written.One ?: break
                    val size = one.datagram.bytes.size
                    sent += OnWire(at, size)
                    if (queued(at) + size > queueBytes) {
                        lost++
                    } else {
                        lineFree = maxOf(lineFree, at) + size * 1_000_000_000L / bytesPerSecond
                        toServer += Crossing(lineFree + oneWay.inWholeNanoseconds, one.datagram, this)
                    }
                    if (pacer.sent(DepartsAt(one.dueNanos), Nanos(now())) is Due.Hold) break
                }
            }
            val sink = WakeSink()
            pacer.offerWake(sink, Nanos(now()))
            if (sink.state() == WakeState.Asked) wakes = at + (sink.earliest().value - now()) + late.inWholeNanoseconds
        }

        /** Moves this flow's pair on by [span]; a timer of the client's quiche runs the client, as its loop's own wake does. */
        fun elapse(span: Duration) = pair.elapse(span) { if (it == pair.client) wakes = 0L }

        fun arrivedAtServer(
            at: Long,
            datagrams: List<QuichePairByHand.Datagram>,
        ) {
            pair.deliver(datagrams, pair.server)
            got += pair.readAll(pair.server, stream).first
            answer(at)
        }

        fun answer(at: Long) {
            for (d in pair.sends(pair.server)) toClient += Crossing(at + oneWay.inWholeNanoseconds, d, this)
        }
    }

    private class Crossing(
        val arrives: Long,
        val datagram: QuichePairByHand.Datagram,
        val flow: Flow,
    )

    val flows = ArrayList<Flow>()
    private val toServer = ArrayDeque<Crossing>()
    private val toClient = ArrayDeque<Crossing>()
    private var lineFree = 0L

    /** Virtual nanoseconds since the first flow could send. */
    var now = 0L
        private set

    private fun queued(at: Long): Long = maxOf(0L, lineFree - at) * bytesPerSecond / 1_000_000_000L

    /** One more client, its handshake done over an empty line; it uploads from the next [run]. */
    suspend fun open(
        env: MigrationSimEnv,
        options: QuicClientOptions,
        late: Duration,
        arrivalsLate: Duration = ZERO,
    ): Flow {
        val pair = QuichePairByHand.open(env, options)
        pair.handshakeUpToTheClientsFinished(oneWay)
        pair.exchange(oneWay) { true }
        return Flow(pair, late, arrivalsLate).also { flows += it }
    }

    /** Runs every flow until [until] on the rig's clock. */
    fun run(until: Duration) {
        val end = until.inWholeNanoseconds
        for (flow in flows) if (now >= flow.heldUntil) flow.turn(now)
        while (now < end) {
            var next = end
            toServer.firstOrNull()?.let { next = minOf(next, it.arrives) }
            for (flow in flows) {
                next = minOf(next, maxOf(minOf(flow.wakes, arrivalRuns(flow)), flow.heldUntil))
                for (conn in listOf(flow.pair.client, flow.pair.server)) {
                    flow.pair.nextTimer(conn)?.let { next = minOf(next, now + maxOf(it.inWholeNanoseconds, 1L)) }
                }
            }
            next = maxOf(next, now)
            for (flow in flows) flow.elapse((next - now).nanoseconds)
            now = next
            for (flow in flows) {
                val datagrams = toServer.dueFor(flow)
                if (datagrams.isNotEmpty()) flow.arrivedAtServer(now, datagrams) else flow.answer(now)
            }
            for (flow in flows) {
                if (now < flow.heldUntil) continue
                if (minOf(arrivalRuns(flow), flow.wakes) > now) continue
                val datagrams = toClient.dueFor(flow)
                flow.pair.deliver(datagrams, flow.pair.client)
                flow.turn(now)
            }
        }
    }

    /** When the first datagram on its way to [flow]'s client makes the client run, or [Long.MAX_VALUE] with none on its way. */
    private fun arrivalRuns(flow: Flow): Long {
        val first = toClient.firstOrNull { it.flow === flow } ?: return Long.MAX_VALUE
        return first.arrives + flow.arrivalsLate.inWholeNanoseconds
    }

    private fun ArrayDeque<Crossing>.dueFor(flow: Flow): List<QuichePairByHand.Datagram> {
        val due = takeWhile { it.arrives <= now }.filter { it.flow === flow }
        removeAll(due.toSet())
        return due.map { it.datagram }
    }

    /** Frees every pair. */
    fun close() = flows.forEach { it.pair.close() }

    private companion object {
        val CHUNK = "x".repeat(65_536)
    }
}
