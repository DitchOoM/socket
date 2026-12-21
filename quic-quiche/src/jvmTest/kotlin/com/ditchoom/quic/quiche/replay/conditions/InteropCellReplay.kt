package com.ditchoom.quic.quiche.replay.conditions

import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The bytes a connection of the interop runner's transfer tests fetches: its generated files are this size. */
internal const val INTEROP_FILE_BYTES = 1024

/**
 * One connection of an interop cell, replayed between our client and our server on a virtual clock: the network's fates are the
 * capture's, applied by order within each direction ([FateScript]); both ends are ours and their entropy is pinned by [seed]
 * ([ConditionReplay]). A datagram's time on the wire is the capture's delay; when it is sent is up to the replayed endpoints.
 */
internal class InteropConnectionReplay(
    val connection: ScheduledConnection,
    val replayed: Replayed,
    /** The kinds each side's replayed datagrams carried, in the order sent. */
    val shapes: Map<Side, List<String>>,
    /** Datagrams sent after the schedule's last, per side: the capture says nothing of their fate. */
    val beyond: Map<Side, Int>,
) {
    /** The client completed its request: it read the file to its end. */
    val downloaded: Boolean get() = replayed.downloaded.isNotEmpty()

    /** How many of each side's first datagrams carried the packet kinds the capture's did, and how many were compared. */
    fun shapeAgreement(side: Side): Pair<Int, Int> {
        val captured = connection.sentBy(side).map { it.shape }
        val ran = shapes.getValue(side)
        val compared = minOf(captured.size, ran.size)
        return (0 until compared).count { captured[it] == ran[it] } to compared
    }

    /** What the replay did, for a failure message and a log: the outcome, and how closely it followed the capture. */
    fun describe(): String =
        buildString {
            append("connection ${connection.ordinal}: ")
            append(if (downloaded) "downloaded at ${replayed.downloaded.first()}" else "no download; ${replayed.describe()}")
            for (side in Side.entries) {
                val (same, of) = shapeAgreement(side)
                append("; ${side.name.lowercase()} sent ${shapes.getValue(side).size} (capture ${connection.sentBy(side).size}), ")
                append("same packet kinds in $same of $of, ${beyond.getValue(side)} past the capture")
            }
        }
}

internal object InteropCellReplay {
    /** Replays [connection] with quiche's draws pinned to [seed]. */
    fun replay(
        connection: ScheduledConnection,
        seed: Long,
    ): InteropConnectionReplay {
        val script = FateScript(connection, connection.typicalDelay())
        val conditions =
            Conditions(
                name = "interop connection ${connection.ordinal}",
                source = "interop-to-sim schedule",
                family = Family.V4,
                evidence = Evidence.BothEnds,
                start = NetUp(NetHandle(NetKind.Ethernet, 1), Validation.Validated),
                echoEvery = 1.seconds,
                idleTimeout = IDLE,
                // One window for the whole run. Its delay and loss are never drawn: the fates come from the script.
                link =
                    listOf(
                        LinkWindow.Flowing(
                            Duration.ZERO,
                            connection.span() + AFTER_LAST,
                            connection.typicalDelay().let {
                                DelayRange(it, it)
                            },
                            PerMille(0),
                            PerMille(0),
                        ),
                    ),
                os = emptyList(),
                runFor = connection.span() + AFTER_LAST,
            )
        val replayed = ConditionReplay(conditions, seed = seed, workload = Workload.Download(INTEROP_FILE_BYTES), fates = script).run()
        return InteropConnectionReplay(connection, replayed, script.shapes.mapValues { it.value.toList() }, script.beyond)
    }

    /** The schedule file [path], or the reason it is not one. */
    fun load(path: File): InteropSchedule =
        when (val read = InteropSchedule.parse(path.readText())) {
            is ScheduleRead.Read -> read.schedule
            is ScheduleRead.Refused -> throw AssertionError("${path.name} line ${read.line}: ${read.why}")
        }

    /** A schedule kept as a test resource under `interop-sim/`. */
    fun resource(name: String): InteropSchedule {
        val stream =
            InteropCellReplay::class.java.getResourceAsStream("/interop-sim/$name.isched")
                ?: throw AssertionError("no test resource interop-sim/$name.isched")
        val text = stream.use { it.readBytes().decodeToString() }
        return when (val read = InteropSchedule.parse(text)) {
            is ScheduleRead.Read -> read.schedule
            is ScheduleRead.Refused -> throw AssertionError("interop-sim/$name.isched line ${read.line}: ${read.why}")
        }
    }

    /**
     * The criterion of the interop runner's transfer tests (handshakeloss, handshakecorruption, ...): every connection of the
     * cell completes its request. Each connection is replayed twice with the same seed and the two runs must agree, which is the
     * test's own proof that the run repeats. Returns the first runs; throws naming every connection that did not complete.
     */
    fun everyConnectionDownloads(schedule: InteropSchedule): List<InteropConnectionReplay> {
        val runs = schedule.connections.map { replay(it, seed = it.ordinal.toLong()) }
        runs.forEach { println("[interop-sim] ${schedule.cell}: ${it.describe()}") }
        val again = schedule.connections.map { replay(it, seed = it.ordinal.toLong()) }
        val drifted = runs.indices.filter { runs[it].downloaded != again[it].downloaded || runs[it].shapes != again[it].shapes }
        if (drifted.isNotEmpty()) {
            throw AssertionError(
                "the replay is not repeatable: connections ${drifted.map {
                    runs[it].connection.ordinal
                }} differ between two runs of one seed",
            )
        }
        val failed = runs.filter { !it.downloaded }
        if (failed.isNotEmpty()) {
            throw AssertionError(
                "${failed.size} of ${runs.size} connections of ${schedule.cell} (runner: ${schedule.runnerResult}) did not complete:\n" +
                    failed.joinToString("\n") { it.describe() },
            )
        }
        return runs
    }

    private val IDLE = 30.seconds
    private val AFTER_LAST = 60.seconds
}
