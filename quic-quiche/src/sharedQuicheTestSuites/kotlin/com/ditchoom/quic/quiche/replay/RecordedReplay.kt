package com.ditchoom.quic.quiche.replay

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.PairOpening
import com.ditchoom.quic.quiche.PairSession
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.StreamRecvResult
import com.ditchoom.quic.quiche.core.observe.DriverCall
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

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
        val length: Int,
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

    /** quiche wrote the end's datagram number [ordinal] for its path [replayed], the end's for its path [recorded]. */
    data class PathDiffers(
        override val role: QuicRole,
        override val at: Duration,
        val ordinal: Int,
        val recorded: Int,
        val replayed: Int,
    ) : RunDivergence

    /** The end's application read [replayed] bytes of [stream] in all, the end's in its recording [recorded]. */
    data class ReadDiffers(
        override val role: QuicRole,
        override val at: Duration,
        val stream: Long,
        val recorded: Long,
        val replayed: Long,
    ) : RunDivergence

    /** quiche answered the end's [call] with [replayed] where the end's answered [recorded]. */
    data class CallAnsweredOtherwise(
        override val role: QuicRole,
        override val at: Duration,
        val call: EndAction.Called,
        val replayed: String,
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

    /** Both ends did what their recordings hold until [role] read, [at] on its clock, a datagram the other end's file no longer holds. */
    data class FollowedToTheCut(
        val role: QuicRole,
        val at: Duration,
    ) : RunCourse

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
    /** How long after the write quiche's pacer wants it on the wire, and what the recording says of that. */
    val hold: Duration,
    val recordedHold: PacerHold,
    /** Its place among the datagrams of both ends, in the order the replay wrote them. */
    val place: Int,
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
                is RunCourse.FollowedToTheCut ->
                    appendLine(
                        "  both ends followed until the other file of ${course.role} ends, at ${course.at}",
                    )
                is RunCourse.LeftRecording -> appendLine("  LEFT THE RECORDING: ${course.divergence}")
            }
            for ((end, recorded) in listOf(client to run.client, server to run.server)) {
                if (recorded.dryPasses == DryPasses.PlacedByRule) {
                    appendLine("  ${end.role}: its dry passes are placed by rule: a step it leaves at may be the rule's error")
                }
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
    val pair = pairOf(env, run, openingOf(env, run))
    try {
        return RecordedReplay(pair, run).run()
    } finally {
        pair.close()
    }
}

private suspend fun pairOf(
    env: MigrationSimEnv,
    run: RecordedRun,
    opening: PairOpening,
): QuichePairByHand =
    QuichePairByHand.open(
        env,
        options = run.client.transport.toOptions(run.alpn),
        serverOptions =
            run.server.transport
                .toOptions(run.alpn)
                .forServer(),
        ceilings = listOf(QuicRole.Client, QuicRole.Server).associateWith { run.ceiling() },
        opening = opening,
    )

/**
 * What the pair of [run] opens with, so that its client's first packet is as long as the recorded one. The padding behind that packet hides two
 * things a recording does not tell: a ticket the server declined, which resumed nothing, and the server's name, which a client that dialled an
 * address does not send. quiche counts their bytes towards the moment it probes its path's size.
 */
private suspend fun openingOf(
    env: MigrationSimEnv,
    run: RecordedRun,
): PairOpening {
    val recorded = run.clientInitial
    if (recorded !is ClientInitial.Of) return run.opening

    suspend fun missing(opening: PairOpening): Int {
        val pair = pairOf(env, run, opening)
        try {
            val first = pair.sendOne(pair.client)
            val replayed = (first as? QuichePairByHand.Written.One)?.let { ClientInitial.of(it.datagram.bytes) }
            return if (replayed is ClientInitial.Of) recorded.bytes - replayed.bytes else 0
        } finally {
            pair.close()
        }
    }

    fun opening(
        session: PairSession,
        serverName: String,
    ) = PairOpening(run.opening.pto, run.opening.serverPto, session, serverName, run.opening.resetToken)

    if (missing(run.opening) == 0) return run.opening
    val sessions =
        if (run.opening.session == PairSession.Fresh) listOf(PairSession.Declined, PairSession.Fresh) else listOf(run.opening.session)
    for (session in sessions) {
        val name = missing(opening(session, AN_ADDRESS))
        if (name == 0) return opening(session, AN_ADDRESS)
        val named = opening(session, "n".repeat(maxOf(name - NAME_EXTENSION, 0)))
        if (name > NAME_EXTENSION && missing(named) == 0) return named
    }
    return run.opening
}

/** A server name that is an address, which no ClientHello names (RFC 6066 section 3). */
private const val AN_ADDRESS = "127.0.0.1"

/** The bytes a ClientHello's server name extension has beside the name. */
private const val NAME_EXTENSION = 9

/** The server's first flight as [env]'s quiche writes it for the options of [run]. */
internal suspend fun replayedServerFlight(
    env: MigrationSimEnv,
    run: RecordedRun,
): ServerFlight {
    val pair = pairOf(env, run, run.opening)
    try {
        pair.deliver(pair.sends(pair.client), pair.server)
        return ServerFlight.of(pair.sends(pair.server).map { it.bytes })
    } finally {
        pair.close()
    }
}

private fun shapeOf(bytes: ByteArray): List<PacketKind> = packetSpans(bytes).map { it.kind }

/**
 * What both ends probed up to: the largest datagram either sent, when that is more than its options' size, as on a loopback
 * interface. Where neither sent one so large, no probe of the recording says there was such a path.
 */
private fun RecordedRun.ceiling(): ReceiveCeiling {
    val largest = (client.actions + server.actions).filterIsInstance<EndAction.Wrote>().maxOfOrNull { it.length } ?: 0
    val options =
        client.transport
            .toOptions(alpn)
            .maxUdpPayloadSize.inWholeBytes
    return if (largest > options) ReceiveCeiling.OfPath(largest) else ReceiveCeiling.OfOptions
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

        /** Whether the recording is past its first datagram larger than an unprobed path carries: its path MTU probe, or its first of a known path. */
        var probed = false
        val wrote = ArrayList<ReplayedWrite>()
        var timers = 0
        val slips = ArrayList<TimerSlip>()
        val read = LinkedHashMap<Long, Receipt>()

        /** How many bytes of each stream quiche took in the recording and has not taken in the replay; negative when it is ahead. */
        val behind = HashMap<Long, Int>()

        /** The bytes of each stream its application had read, by the reads recorded so far. */
        val asked = LinkedHashMap<Long, Long>()
        var unwrittenReads = 0

        /**
         * The most bytes quiche may write now. It probes its path's MTU once the path carried so many bytes, and a replay's datagrams
         * are a byte or two longer or shorter than the recorded ones: without room for the probe it cannot come before the recorded one.
         */
        fun room(recorded: Int = QuichePairByHand.MAX_DATAGRAM): Int = if (probed) recorded else minOf(recorded, UNPROBED)

        /** The room for [action]; for one shorter than a probe on a path whose largest datagram is no longer than its first, too little for one. */
        fun room(action: EndAction.Wrote): Int = if (action.length < UNPROBED) minOf(room(action.room), withoutProbe) else room(action.room)

        /** The room for a pass that wrote nothing. */
        fun dryRoom(): Int = minOf(room(), withoutProbe)

        private val withoutProbe = if (largest <= UNPROBED) UNPROBED - 1 else QuichePairByHand.MAX_DATAGRAM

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

    /** The largest datagram either end sends or takes, which is what a probe asks for. */
    private val largest = minOf(run.client.transport.largest, run.server.transport.largest).inWholeBytes

    private val client = End(run.client, pair.client)
    private val server = End(run.server, pair.server)
    private var places = 0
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
                    Origin.PastTheFile -> course = RunCourse.FollowedToTheCut(end.recorded.role, action.at)
                    is Origin.Wrote -> {
                        pair.deliver(listOf(QuichePairByHand.Datagram(other.written.getValue(from.ordinal), action.on)), end.conn)
                        if (end.recorded.reads == AppReads.OnArrival) readStreams(end)
                    }
                }
            is EndAction.Wrote -> write(end, action)
            is EndAction.WroteNowhere -> pair.sendOne(end.conn, end.room())
            is EndAction.Called -> call(end, action)
            is EndAction.Held -> Unit
            is EndAction.Drained ->
                when (val more = pair.sendOne(end.conn, end.dryRoom(), action.number)) {
                    QuichePairByHand.Written.Nothing -> Unit
                    is QuichePairByHand.Written.One ->
                        leave(
                            RunDivergence.DatagramUnrecorded(
                                end.recorded.role,
                                end.clock,
                                shapeOf(more.datagram.bytes),
                                more.datagram.bytes.size,
                            ),
                        )
                }
            is EndAction.TimerRan -> fire(end, action)
            is EndAction.StreamWritten -> {
                streams += action.stream
                writeRecorded(end, action)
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
            is EndAction.Pinged -> pair.ping(end.conn)
            is EndAction.SparesIssued -> pair.issueSpareCids(end.conn)
        }
    }

    /** Makes the recorded [action] on [end]'s quiche, and holds what it answers to what the recording says where it says it. */
    private fun call(
        end: End,
        action: EndAction.Called,
    ) {
        fun held(
            recorded: Long,
            replayed: Long,
        ) {
            if (recorded != replayed) leave(RunDivergence.CallAnsweredOtherwise(end.recorded.role, end.clock, action, "$replayed"))
        }

        fun stream() = QuicStreamId(action.a)
        when (action.call) {
            DriverCall.Edition, DriverCall.FirstRtt, DriverCall.Resumed, DriverCall.ArrivedOn,
            DriverCall.LeavesOn, DriverCall.WriteRoom, DriverCall.Window, DriverCall.NumberSkipped, DriverCall.Departs,
            -> Unit
            DriverCall.Ping -> pair.ping(end.conn)
            DriverCall.ProbeNow -> held(action.a, pair.probeNow(end.conn).toLong())
            DriverCall.PathProbed -> held(action.b, if (pair.probeWith(action.path, action.a) is ProbeOutcome.Probed) 1L else 0L)
            DriverCall.PathMigrated -> held(action.a, if (pair.migrate(action.path) is MigrateOutcome.Migrated) 1L else 0L)
            DriverCall.PathRequeued -> held(action.a, pair.requeue(action.path).toLong())
            DriverCall.PathRetired -> held(action.a, pair.retirePath(action.path).toLong())
            DriverCall.StreamRead -> readRecorded(end, action)
            DriverCall.StreamStopped -> pair.streamShutdown(end.conn, stream(), 0, action.b)
            DriverCall.StreamReset -> pair.streamShutdown(end.conn, stream(), 1, action.b)
            DriverCall.StreamPriority -> pair.streamPriority(end.conn, stream(), action.b.toInt(), action.b and FLAG != 0L)
            DriverCall.StreamLetGo -> held(action.b, pair.capacity(end.conn, stream()))
            DriverCall.DatagramOffered -> held(action.b, pair.datagramSend(end.conn, action.a.toInt()).toLong())
            DriverCall.DatagramTaken -> held(action.a, pair.datagramReceived(end.conn).toLong())
            DriverCall.DatagramsPurged -> held(action.a, pair.purgeDatagrams(end.conn).toLong())
            DriverCall.EarlyStreamsReset -> error("0-RTT is not replayed")
        }
    }

    /**
     * One recorded write. What quiche takes ends at its congestion window or the peer's, and a replay's packets are a few bytes
     * longer or shorter than the recorded ones (their numbers and acknowledgements differ), so its windows are too: the write
     * offers what the recording's still had to give, less or plus what the replay is ahead or behind, and the two may part by
     * [WINDOW_SLIP] at most.
     */
    private fun writeRecorded(
        end: End,
        action: EndAction.StreamWritten,
    ) {
        val behind = end.behind[action.stream] ?: 0
        val offered = maxOf(action.offered + behind, 0)
        val taken = pair.streamSend(end.conn, QuicStreamId(action.stream), FILLER.repeat(offered), action.end == StreamEnd.Finished)
        val now = behind + maxOf(action.taken, 0) - maxOf(taken, 0)
        end.behind[action.stream] = now
        val answersAlike = (action.taken < 0) == (taken < 0) || now != 0
        if (!answersAlike || kotlin.math.abs(now) > WINDOW_SLIP) {
            leave(RunDivergence.WriteTakenDiffers(end.recorded.role, end.clock, action.stream, action.taken, taken))
        }
    }

    /**
     * One recorded read: the application took so many bytes, which is what opens the peer's window again. A replay's packets
     * number and acknowledge a little differently, so a byte or two of one packet can come in the next: what a read could not
     * take yet, a later one of the stream takes with its own, and [ended] holds the sums to each other.
     */
    private fun readRecorded(
        end: End,
        action: EndAction.Called,
    ) {
        val stream = QuicStreamId(action.a)
        if (action.b < 0L) {
            val answer = pair.readOnce(end.conn, stream, 1)
            if (answer !is StreamRecvResult.Reset || -1L - answer.applicationErrorCode.value != action.b) {
                leave(RunDivergence.CallAnsweredOtherwise(end.recorded.role, end.clock, action, "$answer"))
            }
            return
        }
        val target = (end.asked[action.a] ?: 0L) + action.b.toInt()
        end.asked[action.a] = target
        takeUpTo(end, action.a, target, if (action.b and FLAG != 0L) StreamEnd.Finished else StreamEnd.Open)
    }

    /** Reads what [stream] holds until [end]'s application took [target] bytes of it in all, and its end when that is where it read [until]. */
    private fun takeUpTo(
        end: End,
        stream: Long,
        target: Long,
        until: StreamEnd,
    ) {
        if (end.read[stream]?.finished == StreamEnd.Finished) {
            // The peer sent the end again and the application read it again: a quiche that gives it twice keeps the stream until then.
            if (until == StreamEnd.Finished) pair.readOnce(end.conn, QuicStreamId(stream), 1)
            return
        }
        while (true) {
            val before = end.read[stream] ?: Receipt(stream, 0, StreamEnd.Open)
            if (before.finished == StreamEnd.Finished) return
            val missing = target - before.bytes
            if (missing <= 0L && until == StreamEnd.Open) return
            val answer = pair.readOnce(end.conn, QuicStreamId(stream), maxOf(missing, 0L).toInt())
            if (answer !is StreamRecvResult.Data) return
            if (answer.bytesRead == 0 && !answer.fin) return
            end.read[stream] = Receipt(stream, before.bytes + answer.bytesRead, if (answer.fin) StreamEnd.Finished else StreamEnd.Open)
        }
    }

    private fun write(
        end: End,
        action: EndAction.Wrote,
    ) {
        if (action.length > UNPROBED) end.probed = true
        when (val written = pair.sendOne(end.conn, end.room(action), action.number)) {
            QuichePairByHand.Written.Nothing ->
                leave(RunDivergence.DatagramMissing(end.recorded.role, end.clock, action.ordinal, action.shape))
            is QuichePairByHand.Written.One -> {
                val bytes = written.datagram.bytes
                val shape = shapeOf(bytes)
                end.wrote +=
                    ReplayedWrite(
                        action.ordinal,
                        end.clock,
                        shape,
                        bytes.size,
                        action.length,
                        holdOf(end, written),
                        action.hold,
                        places++,
                    )
                if (shape != action.shape) {
                    leave(RunDivergence.DatagramDiffers(end.recorded.role, end.clock, action.ordinal, action.shape, shape))
                } else if (written.datagram.clientEndpoint != action.on) {
                    leave(
                        RunDivergence.PathDiffers(end.recorded.role, end.clock, action.ordinal, action.on, written.datagram.clientEndpoint),
                    )
                } else {
                    end.written[action.ordinal] = bytes
                }
            }
        }
    }

    private fun holdOf(
        end: End,
        written: QuichePairByHand.Written.One,
    ): Duration = maxOf(written.dueNanos.nanoseconds - end.clock, Duration.ZERO)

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
        for ((stream, bytes) in end.asked) {
            val got = end.read[stream]?.bytes ?: 0
            if (got.toLong() != bytes) leave(RunDivergence.ReadDiffers(end.recorded.role, end.clock, stream, bytes, got.toLong()))
        }
    }

    private fun leave(divergence: RunDivergence) {
        if (course == RunCourse.FollowedRecording) course = RunCourse.LeftRecording(divergence)
    }

    private companion object {
        /** The largest datagram of a path no probe was acknowledged on. */
        const val UNPROBED = 1200

        /** How far quiche's windows in a replay and its recording may part, in bytes: one datagram of the least size a path carries. */
        const val WINDOW_SLIP = 1200

        /** The bit a yes sets above a 32-bit number in a [DriverCall]. */
        const val FLAG = 1L shl 32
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
