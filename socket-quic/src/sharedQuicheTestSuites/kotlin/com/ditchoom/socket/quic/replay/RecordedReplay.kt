package com.ditchoom.socket.quic.replay

import com.ditchoom.socket.quic.MigrationSimEnv
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.QuichePairByHand
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Where a fresh quiche pair stopped doing what a [RecordedRun]'s ends did. */
internal sealed interface RunDivergence {
    val role: QuicRole
    val at: Duration

    /** quiche had nothing to write where the end's wrote its datagram number [ordinal]. */
    data class DatagramMissing(
        override val role: QuicRole,
        override val at: Duration,
        val ordinal: Int,
        val recorded: List<PacketKind>,
    ) : RunDivergence

    /** quiche wrote the end's datagram number [ordinal] coalescing other packet types than the recorded one. */
    data class DatagramDiffers(
        override val role: QuicRole,
        override val at: Duration,
        val ordinal: Int,
        val recorded: List<PacketKind>,
        val replayed: List<PacketKind>,
    ) : RunDivergence

    /** quiche had a datagram more to write where the end's pass found it had nothing. */
    data class DatagramUnrecorded(
        override val role: QuicRole,
        override val at: Duration,
        val replayed: List<PacketKind>,
    ) : RunDivergence

    /** quiche's timer was not due where the end's ran it, falling due only [dueAt]. */
    data class TimerNotDue(
        override val role: QuicRole,
        override val at: Duration,
        val dueAt: Moment,
    ) : RunDivergence

    /** quiche took [replayed] of the application's write where the end's took [recorded]. */
    data class WriteTakenDiffers(
        override val role: QuicRole,
        override val at: Duration,
        val stream: Long,
        val recorded: Int,
        val replayed: Int,
    ) : RunDivergence

    /** The end read the other end's datagram number [ordinal], which the replay's other end never wrote. */
    data class ReadNeverWritten(
        override val role: QuicRole,
        override val at: Duration,
        val ordinal: Int,
    ) : RunDivergence

    /** The end's connection stood otherwise than its recording's when the recording stopped. */
    data class EndsDifferently(
        override val role: QuicRole,
        override val at: Duration,
        val recorded: RecordedEnding,
        val replayed: QuichePairByHand.Ending,
    ) : RunDivergence
}

internal sealed interface RunCourse {
    /** Both ends did what their recordings hold, and ended as they did. */
    data object FollowedRecording : RunCourse

    data class LeftRecording(
        val divergence: RunDivergence,
    ) : RunCourse
}

/** One datagram an end's quiche wrote in the replay, beside the recorded one. */
internal class ReplayedWrite(
    val ordinal: Int,
    val at: Duration,
    val shape: List<PacketKind>,
    val length: Int,
    val recordedLength: Int,
)

/**
 * A recorded firing where the replay's quiche fell due a hair later, within [TIMER_PRECISION]: the end's clock reads
 * [ranAt] from there. The recording's times are its loop's clock readings, microseconds off the ones quiche made.
 */
internal class TimerSlip(
    val recorded: Duration,
    val ranAt: Duration,
)

/** What the application of an end read of [stream]. */
internal class Receipt(
    val stream: Long,
    val bytes: Int,
    val finished: StreamEnd,
)

internal class EndReport(
    val role: QuicRole,
    val wrote: List<ReplayedWrite>,
    /** How many times quiche's timeout ran: once for each firing the end recorded, and never otherwise. */
    val timers: Int,
    val slips: List<TimerSlip>,
    val read: List<Receipt>,
    /** Datagrams the end read that the other end's quiche never wrote in its recording, so were not replayed. */
    val unwrittenReads: Int,
    val ending: QuichePairByHand.Ending,
)

internal class RunReplayReport(
    val run: RecordedRun,
    val course: RunCourse,
    val client: EndReport,
    val server: EndReport,
) {
    fun describe(): String =
        buildString {
            appendLine("replay of \"${run.name}\":")
            when (course) {
                RunCourse.FollowedRecording -> appendLine("  both ends followed their recordings to the end")
                is RunCourse.LeftRecording -> appendLine("  LEFT THE RECORDING: ${course.divergence}")
            }
            for ((end, recorded) in listOf(client to run.client, server to run.server)) {
                appendLine(
                    "  ${end.role}: ended ${end.ending}, recorded ${recorded.end}; ${end.timers} timeouts run; " +
                        "${end.unwrittenReads} reads of unwritten datagrams",
                )
                end.read.forEach { appendLine("    read stream ${it.stream}: ${it.bytes} bytes, ${it.finished}") }
                end.slips.forEach { appendLine("    timer recorded at ${it.recorded} ran at ${it.ranAt}") }
                end.wrote.forEach {
                    appendLine(
                        "    datagram ${it.ordinal} at ${it.at.inWholeMicroseconds} us ${it.shape} ${it.length} B (recorded ${it.recordedLength} B)",
                    )
                }
            }
        }
}

/**
 * Put a fresh quiche pair through [run]: each end does what its recording holds, in the order it holds it, on the clock
 * it recorded. A datagram an end reads is the one the replay's other end wrote in its place, so an end that reads waits
 * for the other to have written it; nothing else joins the two clocks, and nothing is modelled. Each datagram an end's
 * quiche writes is held to the recorded one's packet types, a pass that found quiche dry to quiche being dry, a recorded
 * firing to quiche's timer being due, and the application's write to what quiche took. The first difference is the
 * replay's [RunDivergence]; the replay stops there.
 */
internal suspend fun replayRecording(
    env: MigrationSimEnv,
    run: RecordedRun,
): RunReplayReport {
    val pair =
        QuichePairByHand.open(
            env,
            options = run.client.transport.toOptions(run.alpn),
            serverOptions = run.server.transport.toOptions(run.alpn),
        )
    try {
        return RecordedReplay(pair, run).run()
    } finally {
        pair.close()
    }
}

private class RecordedReplay(
    private val pair: QuichePairByHand,
    private val run: RecordedRun,
) {
    /** Whether an end did its next action, waits for the other end, or has done all of them. */
    private enum class Step { Did, Waits, Done }

    private inner class End(
        val recorded: RecordedEnd,
        val conn: QuicheConn,
    ) {
        var next = 0
        var clock = Duration.ZERO
        val written = HashMap<Int, ByteArray>()
        val wrote = ArrayList<ReplayedWrite>()
        var timers = 0
        val slips = ArrayList<TimerSlip>()
        val read = LinkedHashMap<Long, Receipt>()
        var unwrittenReads = 0

        fun report() =
            EndReport(
                recorded.role,
                wrote.toList(),
                timers,
                slips.toList(),
                read.values.sortedBy { it.stream },
                unwrittenReads,
                pair.ending(conn),
            )
    }

    private val client = End(run.client, pair.client)
    private val server = End(run.server, pair.server)
    private var course: RunCourse = RunCourse.FollowedRecording

    /** Every stream either end's application wrote, which both applications read. */
    private val streams = LinkedHashSet<Long>()

    fun run(): RunReplayReport {
        while (course == RunCourse.FollowedRecording) {
            val clientStep = drive(client, server)
            val serverStep = drive(server, client)
            if (clientStep == Step.Done && serverStep == Step.Done) break
            // Neither end moved: one waits for a datagram the other will never write.
            if (clientStep != Step.Did && serverStep != Step.Did) stuck(if (clientStep == Step.Waits) client else server)
        }
        if (course == RunCourse.FollowedRecording) {
            ended(client)
            ended(server)
        }
        return RunReplayReport(run, course, client.report(), server.report())
    }

    /** Runs [end]'s actions until it waits for [other] or has none left; [Step.Did] when it did any. */
    private fun drive(
        end: End,
        other: End,
    ): Step {
        var did = false
        while (course == RunCourse.FollowedRecording) {
            val action = end.recorded.actions.getOrNull(end.next) ?: return if (did) Step.Did else Step.Done
            if (action is EndAction.Read && action.from is Origin.Wrote && action.from.ordinal !in other.written) {
                return if (did) Step.Did else Step.Waits
            }
            end.next++
            did = true
            act(end, other, action)
        }
        return Step.Did
    }

    private fun stuck(end: End) {
        val read = end.recorded.actions[end.next] as EndAction.Read
        leave(RunDivergence.ReadNeverWritten(end.recorded.role, read.at, (read.from as Origin.Wrote).ordinal))
    }

    private fun act(
        end: End,
        other: End,
        action: EndAction,
    ) {
        clockAt(end, action.at)
        when (action) {
            is EndAction.Read ->
                when (val from = action.from) {
                    Origin.Unwritten -> end.unwrittenReads++
                    is Origin.Wrote -> {
                        pair.deliver(listOf(QuichePairByHand.Datagram(other.written.getValue(from.ordinal), PRIMARY_ENDPOINT)), end.conn)
                        readStreams(end)
                    }
                }
            is EndAction.Wrote -> write(end, action)
            is EndAction.Drained ->
                when (val more = pair.sendOne(end.conn)) {
                    QuichePairByHand.Written.Nothing -> Unit
                    is QuichePairByHand.Written.One ->
                        leave(RunDivergence.DatagramUnrecorded(end.recorded.role, end.clock, shapeOf(more.datagram.bytes)))
                }
            is EndAction.TimerRan -> fire(end, action)
            is EndAction.StreamWritten -> {
                streams += action.stream
                val taken =
                    pair.streamSend(
                        end.conn,
                        QuicStreamId(action.stream),
                        FILLER.repeat(action.offered),
                        action.end == StreamEnd.Finished,
                    )
                if (taken != action.taken) {
                    leave(RunDivergence.WriteTakenDiffers(end.recorded.role, end.clock, action.stream, action.taken, taken))
                }
            }
            is EndAction.CloseAsked -> pair.closeWith(end.conn, action.error)
            is EndAction.IdIssued ->
                pair.newScid(
                    end.conn,
                    retireIfNeeded =
                        when (action.atLimit) {
                            IdLimit.Refuse -> false
                            IdLimit.PushOut -> true
                        },
                )
            is EndAction.SparesIssued -> pair.issueSpareCids(end.conn)
        }
    }

    private fun write(
        end: End,
        action: EndAction.Wrote,
    ) {
        when (val written = pair.sendOne(end.conn)) {
            QuichePairByHand.Written.Nothing ->
                leave(RunDivergence.DatagramMissing(end.recorded.role, end.clock, action.ordinal, action.shape))
            is QuichePairByHand.Written.One -> {
                val bytes = written.datagram.bytes
                val shape = shapeOf(bytes)
                end.wrote += ReplayedWrite(action.ordinal, end.clock, shape, bytes.size, action.length)
                if (shape != action.shape) {
                    leave(RunDivergence.DatagramDiffers(end.recorded.role, end.clock, action.ordinal, action.shape, shape))
                } else {
                    end.written[action.ordinal] = bytes
                }
            }
        }
    }

    /**
     * quiche's timeout runs once, as the core's does. The core records a firing only once quiche's timer has fallen due, so
     * the replay's quiche must be due too: one due later by no more than the clocks' precision runs at its due time.
     */
    private fun fire(
        end: End,
        action: EndAction.TimerRan,
    ) {
        when (val timer = pair.timer(end.conn)) {
            QuichePairByHand.Timer.Unarmed -> return leave(RunDivergence.TimerNotDue(end.recorded.role, end.clock, Moment.Never))
            is QuichePairByHand.Timer.DueIn ->
                if (timer.span > Duration.ZERO) {
                    if (timer.span > TIMER_PRECISION) {
                        return leave(RunDivergence.TimerNotDue(end.recorded.role, end.clock, Moment.At(end.clock + timer.span)))
                    }
                    clockAt(end, end.clock + timer.span)
                    end.slips += TimerSlip(action.at, end.clock)
                }
        }
        pair.runTimeout(end.conn)
        end.timers++
    }

    /** The application reads what every stream holds for it, as the core's read it on arrival. */
    private fun readStreams(end: End) {
        for (stream in streams) {
            val (text, finished) = pair.readText(end.conn, QuicStreamId(stream))
            val before = end.read[stream]
            if (text.isEmpty() && !finished && before == null) continue
            end.read[stream] =
                Receipt(
                    stream,
                    (before?.bytes ?: 0) + text.length,
                    if (finished) StreamEnd.Finished else before?.finished ?: StreamEnd.Open,
                )
        }
    }

    /** The end's clock moves to [at], never back: a slipped timer leaves it ahead of the recording's next times. */
    private fun clockAt(
        end: End,
        at: Duration,
    ) {
        end.clock = maxOf(end.clock, at)
        pair.clockAt(end.conn, end.clock)
    }

    private fun ended(end: End) {
        val replayed = pair.ending(end.conn)
        val agrees =
            when (val recorded = end.recorded.end) {
                RecordedEnding.Open -> replayed == QuichePairByHand.Ending.Open
                RecordedEnding.ClosedLocally -> replayed == QuichePairByHand.Ending.ClosedLocally
                RecordedEnding.ClosedByPeer -> replayed == QuichePairByHand.Ending.ClosedByPeer
                is RecordedEnding.Otherwise -> true
            }
        if (!agrees) leave(RunDivergence.EndsDifferently(end.recorded.role, end.clock, end.recorded.end, replayed))
    }

    private fun leave(divergence: RunDivergence) {
        if (course == RunCourse.FollowedRecording) course = RunCourse.LeftRecording(divergence)
    }

    private fun shapeOf(bytes: ByteArray): List<PacketKind> = packetSpans(bytes).map { it.kind }

    private companion object {
        const val PRIMARY_ENDPOINT = 0
        const val FILLER = "x"

        /**
         * How much later than a recorded firing the replay's quiche may fall due. A recording's times are its loop's clock
         * readings, microseconds off quiche's own; where an RTT sample sits that close to RFC 9002 §5.3's edge for taking
         * the peer's ACK delay off it, the two estimates part by that delay, at most its default max_ack_delay (RFC 9000
         * §18.2).
         */
        val TIMER_PRECISION = 25.milliseconds
    }
}
