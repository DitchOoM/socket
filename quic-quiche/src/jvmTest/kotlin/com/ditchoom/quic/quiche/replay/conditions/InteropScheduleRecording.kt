@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.CaptureVerdict
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ConformanceCase
import com.ditchoom.sansio.ConformanceEnds
import com.ditchoom.sansio.ConformanceTool
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.LayerEvent
import com.ditchoom.sansio.Licence
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.Provenance
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.recordConformance
import kotlin.time.Duration.Companion.microseconds

/**
 * An interop cell's schedule as one `socket-recording v5` SYNTHETIC file, the one recording format (the `.isched` text is the
 * converter's input only and is no longer written or committed as a test resource). A cell has a session `cell/1` holding what the
 * header of the text held, and one session `udp/<n>` for each connection, whose facts are the datagrams in the order they were sent,
 * each stamped with its send time on the capture's clock:
 *
 * ```
 * cell/ours (text "server")   cell/source (text)   cell/runner-result (text "failed")
 * udp/sent-c2s (shape text, size)  then one of  udp/delivered (delay us) | udp/dropped | udp/corrupted (delay us, first) + udp/corrupted-bytes (count)
 * ```
 *
 * A capture between the interop runner's simulator and our own endpoint holds no payload and no address, only sizes, kinds and times;
 * the file goes through the same scrubber and guards as every conformance capture ([recordConformance]).
 */
internal object InteropScheduleRecording {
    private const val LAYER = "udp"
    private const val CELL = "cell"
    private val cellSession = Where.Session("cell/1")

    private class SettableClock : Clock {
        var now = 0L

        override fun now(): Nanos = Nanos(now)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    /** The file of [schedule], made from the text with sha-256 [inputSha256] at [commit]. */
    fun write(
        schedule: InteropSchedule,
        commit: String,
        inputSha256: String,
    ): ByteArray {
        val memory = BufferFactory.managed()
        val recorder = Recorder(64.MiB, WhenFull.Stop)
        val clock = SettableClock()
        val on = Replaying.of(recorder, clock, memory, SentBytes.Keep) as Replaying.On
        val connections = ArrayList<RecordedConnection>()
        connections += RecordedConnection(cellSession, "interop-cell/1", Origin.Unknown)
        val meta = on.lane(cellSession, CELL)
        meta.tell("ours", text(memory, schedule.ours.name.lowercase()), 0)
        meta.tell("source", text(memory, schedule.source), 0)
        meta.tell("runner-result", text(memory, schedule.runnerResult), 0)
        for (connection in schedule.connections) {
            val session = Where.Session("udp/${connection.ordinal}")
            connections += RecordedConnection(session, "udp-fate/1", Origin.Unknown)
            val lane = on.lane(session, LAYER)
            val ordinals = Side.entries.associateWith { 0 }.toMutableMap()
            for (d in connection.datagrams) {
                ordinals[d.sender] = ordinals.getValue(d.sender) + 1
                require(
                    d.ordinal == ordinals.getValue(d.sender),
                ) { "connection ${connection.ordinal}: datagrams are not numbered in sending order" }
                clock.now = d.at.inWholeMicroseconds * 1000
                lane.tell(if (d.sender == Side.Client) "sent-c2s" else "sent-s2c", text(memory, d.shape), d.size.toLong())
                when (val fate = d.fate) {
                    is ScriptedFate.Delivered -> lane.tell("delivered", fate.delay.inWholeMicroseconds)
                    ScriptedFate.Dropped -> lane.tell("dropped")
                    is ScriptedFate.Corrupted -> {
                        lane.tell("corrupted", fate.delay.inWholeMicroseconds, fate.first.toLong())
                        lane.tell("corrupted-bytes", fate.bytes.toLong())
                    }
                }
            }
        }
        val provenance =
            Provenance(
                ConformanceCase("interop-cell", schedule.cell),
                ConformanceTool("interop-to-sim", "v1", commit, inputSha256),
                Licence("Apache-2.0", "LICENSE.md"),
                "udp-fates",
                if (schedule.runnerResult == "succeeded") CaptureVerdict.Passed else CaptureVerdict.Failed,
            )
        val file: PlatformBuffer =
            recorder.recording().recordConformance(
                memory,
                Connections.of(connections),
                provenance,
                ConformanceEnds.loopback("127.0.0.1", "127.0.0.1"),
            )
        recorder.release()
        return ByteArray(file.limit()) { file[it] }.also { file.freeNativeMemory() }
    }

    private fun text(
        memory: BufferFactory,
        value: String,
    ): com.ditchoom.buffer.ReadBuffer {
        // A part is never empty: a text with nothing in it is written as one dash and read back as nothing.
        val bytes = value.ifEmpty { EMPTY }.encodeToByteArray()
        val out = memory.allocate(bytes.size.bytes)
        for (b in bytes) out.writeByte(b)
        out.resetForRead()
        return out
    }

    /** The schedule in [file], or the reason it is not one. */
    fun read(file: ByteArray): InteropSchedule {
        val memory = BufferFactory.managed()
        val buffer = memory.allocate(maxOf(file.size, 1).bytes)
        for (b in file) buffer.writeByte(b)
        buffer.resetForRead()
        val back = RecordingFile.read(buffer, memory)
        buffer.freeNativeMemory()
        val replayable = back as? ReadBack.Replayable ?: throw AssertionError("not a recording that can be played: $back")
        try {
            var ours = ""
            var source = ""
            var result = "unknown"
            val datagrams = LinkedHashMap<Int, MutableList<ScheduledDatagram>>()
            val ordinals = HashMap<Int, MutableMap<Side, Int>>()
            var pending: Triple<Int, Side, Pair<Long, String>>? = null
            var corrupted: Pair<Long, Int>? = null
            var sizeOf = 0

            fun flush(fate: ScriptedFate) {
                val (connection, side, sent) = pending ?: return
                val n = ordinals.getOrPut(connection) { Side.entries.associateWith { 0 }.toMutableMap() }
                n[side] = n.getValue(side) + 1
                datagrams.getOrPut(connection) { mutableListOf() } +=
                    ScheduledDatagram(side, n.getValue(side), sent.first.microseconds, sizeOf, sent.second, fate)
                pending = null
            }
            for (kept in replayable.recorder.recording().all) {
                val fact = kept.fact as? LayerEvent ?: continue
                val call = fact.call
                val session = fact.at.name
                if (session == cellSession.name) {
                    val value = textOf(call)
                    when (fact.event) {
                        "ours" -> ours = value
                        "source" -> source = value
                        "runner-result" -> result = value
                    }
                    continue
                }
                val connection = session.substringAfter("udp/").toInt()
                when (fact.event) {
                    "sent-c2s", "sent-s2c" -> {
                        pending =
                            Triple(
                                connection,
                                if (fact.event == "sent-c2s") Side.Client else Side.Server,
                                (kept.at.raw / 1000) to textOf(call),
                            )
                        sizeOf = call.number(0).toInt()
                    }
                    "delivered" -> flush(ScriptedFate.Delivered(call.number(0).microseconds))
                    "dropped" -> flush(ScriptedFate.Dropped)
                    "corrupted" -> corrupted = call.number(0) to call.number(1).toInt()
                    "corrupted-bytes" -> {
                        val (delay, first) = corrupted ?: throw AssertionError("corrupted-bytes with no corrupted before it")
                        flush(ScriptedFate.Corrupted(delay.microseconds, first, call.number(0).toInt()))
                        corrupted = null
                    }
                    else -> throw AssertionError("an event this reader does not know: ${fact.layer}")
                }
            }
            val provenance = (replayable.provenance as com.ditchoom.sansio.ToolSource.Named).provenance
            return InteropSchedule(
                provenance.case.id,
                result,
                source,
                if (ours == "server") Side.Server else Side.Client,
                datagrams.map { (ordinal, list) -> ScheduledConnection(ordinal, list) },
            )
        } finally {
            replayable.release()
        }
    }

    private fun textOf(call: CallParts): String = if (call.partCount == 0) "" else call.textOf(0).let { if (it == EMPTY) "" else it }

    private const val EMPTY = "-"
}
