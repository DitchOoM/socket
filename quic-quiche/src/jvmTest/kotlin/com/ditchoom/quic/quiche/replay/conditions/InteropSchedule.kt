package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.quiche.replay.PacketKind
import com.ditchoom.quic.quiche.replay.packetSpans
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/** What the interop runner's network simulator did to one datagram, as the two captures of its link show it. */
internal sealed interface ScriptedFate {
    /** It arrived [delay] after it was sent. */
    data class Delivered(
        val delay: Duration,
    ) : ScriptedFate

    /** It never arrived (dropped, or damaged where the capture cannot see). */
    data object Dropped : ScriptedFate

    /** It arrived [delay] after it was sent with [bytes] bytes changed, the first at offset [first]. */
    data class Corrupted(
        val delay: Duration,
        val first: Int,
        val bytes: Int,
    ) : ScriptedFate
}

/** One datagram of the schedule: [sender]'s number [ordinal] in its direction, sent [at] after the connection's first. */
internal data class ScheduledDatagram(
    val sender: Side,
    val ordinal: Int,
    val at: Duration,
    val size: Int,
    /** The coalesced packet kinds, one letter each: I Initial, Z 0-RTT, H Handshake, R Retry, V version negotiation, 1 short. */
    val shape: String,
    val fate: ScriptedFate,
)

/** One connection of a cell: a client and a server and the datagrams between them, in the order they were sent. */
internal class ScheduledConnection(
    val ordinal: Int,
    val datagrams: List<ScheduledDatagram>,
) {
    fun sentBy(side: Side): List<ScheduledDatagram> = datagrams.filter { it.sender == side }

    /** The middle delay of the datagrams that arrived; what a datagram sent after the schedule's last takes. */
    fun typicalDelay(): Duration =
        datagrams
            .mapNotNull {
                when (val fate = it.fate) {
                    is ScriptedFate.Delivered -> fate.delay
                    is ScriptedFate.Corrupted -> fate.delay
                    ScriptedFate.Dropped -> null
                }
            }.sorted()
            .let { if (it.isEmpty()) FALLBACK_DELAY else it[it.size / 2] }

    /** Time from the first datagram to the last one sent. */
    fun span(): Duration = datagrams.maxOfOrNull { it.at } ?: Duration.ZERO

    private companion object {
        val FALLBACK_DELAY = Duration.parse("15ms")
    }
}

/** A cell's schedule (format `interop-sim-schedule`, version 1; docs/docs/quic/interop-to-sim.md). */
internal class InteropSchedule(
    /** `<direction>/<peer>/<test>`. */
    val cell: String,
    /** What the interop runner said the cell did, from the run the schedule was made from. */
    val runnerResult: String,
    val source: String,
    /** Which end our endpoint was in the cell; the replay runs ours on both. */
    val ours: Side,
    val connections: List<ScheduledConnection>,
) {
    val test: String get() = cell.substringAfterLast('/')

    companion object {
        const val FORMAT = "interop-sim-schedule"
        const val VERSION = 1

        /** The schedule in [text], or the first line that is not one. */
        fun parse(text: String): ScheduleRead {
            val lines = text.lines()

            fun refuse(
                at: Int,
                why: String,
            ) = ScheduleRead.Refused(at + 1, why)
            if (lines.firstOrNull()?.trim() != "$FORMAT $VERSION") {
                return refuse(0, "the first line must be '$FORMAT $VERSION'")
            }
            var cell = ""
            var result = "unknown"
            var source = ""
            var ours: Side? = null
            var declared = -1
            val connections = mutableListOf<ScheduledConnection>()
            var current: MutableList<ScheduledDatagram>? = null
            var currentOrdinal = 0

            fun close() {
                current?.let { connections += ScheduledConnection(currentOrdinal, it.toList()) }
            }
            for ((index, raw) in lines.withIndex().drop(1)) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val words = line.split(' ').filter { it.isNotEmpty() }
                when (words[0]) {
                    "cell" -> {
                        cell = words.getOrNull(1) ?: return refuse(index, "cell needs a name")
                        result = words.firstOrNull { it.startsWith("runner-result=") }?.substringAfter('=') ?: "unknown"
                    }
                    "source" -> source = line.removePrefix("source").trim()
                    "ours" ->
                        ours =
                            when (words.getOrNull(1)) {
                                "client" -> Side.Client
                                "server" -> Side.Server
                                else -> return refuse(index, "ours is client or server")
                            }
                    "connections" -> declared = words.getOrNull(1)?.toIntOrNull() ?: return refuse(index, "connections needs a count")
                    "connection" -> {
                        close()
                        currentOrdinal = words.getOrNull(1)?.toIntOrNull() ?: return refuse(index, "connection needs its number")
                        current = mutableListOf()
                    }
                    "d" -> {
                        val into = current ?: return refuse(index, "a datagram line outside a connection")
                        when (val read = datagram(words)) {
                            is DatagramRead.Ok -> into += read.datagram
                            is DatagramRead.Bad -> return refuse(index, read.why)
                        }
                    }
                    else -> return refuse(index, "unknown line '${words[0]}'")
                }
            }
            close()
            if (declared !=
                connections.size
            ) {
                return refuse(lines.size - 1, "the header says $declared connections, the file holds ${connections.size}")
            }
            return ScheduleRead.Read(InteropSchedule(cell, result, source, ours ?: return refuse(0, "no 'ours' line"), connections))
        }

        private sealed interface DatagramRead {
            class Ok(
                val datagram: ScheduledDatagram,
            ) : DatagramRead

            class Bad(
                val why: String,
            ) : DatagramRead
        }

        /** `d <c2s|s2c> <n> t=<us> size=<bytes> shape=<kinds> delivered at=<us> | dropped | corrupted at=<us> first=<n> bytes=<n>`. */
        private fun datagram(words: List<String>): DatagramRead {
            val sender =
                when (words.getOrNull(1)) {
                    "c2s" -> Side.Client
                    "s2c" -> Side.Server
                    else -> return DatagramRead.Bad("the direction is c2s or s2c")
                }
            val ordinal = words.getOrNull(2)?.toIntOrNull() ?: return DatagramRead.Bad("the datagram needs its number")
            val keys = words.drop(3).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            val at = keys["t"]?.toLongOrNull() ?: return DatagramRead.Bad("t= is microseconds")
            val size = keys["size"]?.toIntOrNull() ?: return DatagramRead.Bad("size= is bytes")
            val shape = keys["shape"] ?: return DatagramRead.Bad("shape= is missing")
            val fate =
                when (words.drop(3).firstOrNull { '=' !in it }) {
                    "dropped" -> ScriptedFate.Dropped
                    "delivered" ->
                        ScriptedFate.Delivered(
                            ((keys["at"]?.toLongOrNull() ?: return DatagramRead.Bad("at= is microseconds")) - at).microseconds,
                        )
                    "corrupted" ->
                        ScriptedFate.Corrupted(
                            ((keys["at"]?.toLongOrNull() ?: return DatagramRead.Bad("at= is microseconds")) - at).microseconds,
                            keys["first"]?.toIntOrNull() ?: return DatagramRead.Bad("first= is a byte offset"),
                            keys["bytes"]?.toIntOrNull() ?: return DatagramRead.Bad("bytes= is a count"),
                        )
                    else -> return DatagramRead.Bad("the fate is delivered, dropped or corrupted")
                }
            if (fate is ScriptedFate.Delivered && fate.delay.isNegative()) return DatagramRead.Bad("a datagram arrives before it is sent")
            return DatagramRead.Ok(ScheduledDatagram(sender, ordinal, at.microseconds, size, shape, fate))
        }
    }
}

internal sealed interface ScheduleRead {
    class Read(
        val schedule: InteropSchedule,
    ) : ScheduleRead

    /** Line [line] (from 1) is not valid. */
    data class Refused(
        val line: Int,
        val why: String,
    ) : ScheduleRead
}

/**
 * The fates of one connection, handed out by order: a side's n-th datagram takes the n-th fate the schedule holds for that
 * side. After the schedule's last the datagram is delivered [after] later; [beyond] counts those. Records the shape of
 * each datagram the replay sent so a report can say how closely the replay followed the capture.
 */
internal class FateScript(
    connection: ScheduledConnection,
    private val after: Duration,
) {
    private val fates = Side.entries.associateWith { side -> connection.sentBy(side).map { it.fate } }
    private val taken = Side.entries.associateWith { 0 }.toMutableMap()

    /** The kinds each side's replayed datagrams carried, in the order sent. */
    val shapes: Map<Side, MutableList<String>> = Side.entries.associateWith { mutableListOf() }

    /** How many datagrams each side sent past the schedule's last. */
    val beyond: Map<Side, Int> get() = Side.entries.associateWith { (taken.getValue(it) - fates.getValue(it).size).coerceAtLeast(0) }

    fun next(
        from: Side,
        bytes: ByteArray,
    ): ScriptedFate {
        shapes.getValue(from) += kinds(bytes)
        val n = taken.getValue(from)
        taken[from] = n + 1
        return fates.getValue(from).getOrNull(n) ?: ScriptedFate.Delivered(after)
    }

    private fun kinds(bytes: ByteArray): String =
        packetSpans(bytes)
            .joinToString(",") {
                when (it.kind) {
                    PacketKind.Initial -> "I"
                    PacketKind.ZeroRtt -> "Z"
                    PacketKind.Handshake -> "H"
                    PacketKind.Retry -> "R"
                    PacketKind.OneRtt -> "1"
                }
            }.ifEmpty { "?" }
}
