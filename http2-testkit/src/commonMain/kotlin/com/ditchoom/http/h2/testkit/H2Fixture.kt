package com.ditchoom.http.h2.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.CaptureVerdict
import com.ditchoom.sansio.LayerEvent
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.testkit.conformance.CaseId

/** The HTTP/2 connection preface a client opens with (RFC 9113 section 3.4). */
internal const val PREFACE: String = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

/** How the tool left a connection: it closed its side, or the capture ended with it open. */
public enum class ClientEnding { Closed, Open }

/** A frame the server wrote as the capture kept it: the nine bytes of its header, parsed. */
public class FrameSeen(
    public val type: Int,
    public val flags: Int,
    public val stream: Int,
    public val length: Int,
) {
    /** The bytes the frame took on the wire: its header and its payload. */
    public val wireBytes: Int get() = HEADER + length

    override fun equals(other: Any?): Boolean =
        other is FrameSeen && other.type == type && other.flags == flags && other.stream == stream && other.length == length

    override fun hashCode(): Int = ((type * 31 + flags) * 31 + stream) * 31 + length

    override fun toString(): String = "FrameSeen(type=$type, flags=$flags, stream=$stream, $length B)"

    internal companion object {
        const val HEADER = 9
    }
}

/**
 * One step of what the tool sent: [bytes] it sent without waiting for the server, then the [awaits] it waited for before the next
 * step: the frames the server wrote after those bytes in the capture, in order. A peer paced by frames sends the next phase once
 * the server has written the first of them ([FramePacer]); how many bytes the server wrote on the way does not matter.
 */
public class H2Phase internal constructor(
    private val kept: PlatformBuffer,
    public val awaits: List<FrameSeen>,
) {
    /** The client's bytes of this phase; a new view each time, so every reader has its own position. */
    public fun bytes(): ReadBuffer = kept.slice()

    /** How many bytes. */
    public val size: Int get() = kept.limit()

    override fun toString(): String = "H2Phase($size B, awaits=${awaits.map { it.type }})"
}

/**
 * One connection of a case as the tool made it: [hello] (the preface, the client's SETTINGS and its ACK of ours, which every
 * connection starts with and a server's own test rig sends itself), then the [phases]. [finished] says the tool closed its side.
 */
public class H2Connection internal constructor(
    private val helloKept: PlatformBuffer,
    public val phases: List<H2Phase>,
    public val ending: ClientEnding,
    /** Every frame the server wrote in the capture, in order: its own hello included. */
    public val serverFrames: List<FrameSeen>,
) {
    /** Whether the tool closed its side of the connection ([ClientEnding.Closed]). */
    public val finished: Boolean get() = ending == ClientEnding.Closed

    /** The bytes the tool sent before the case's own: a new view each time. */
    public fun hello(): ReadBuffer = helloKept.slice()

    /** The client's bytes in order, hello first, as one stream. */
    public fun stream(): List<ReadBuffer> = listOf(hello()) + phases.map { it.bytes() }

    override fun toString(): String = "H2Connection(hello ${helloKept.limit()} B, ${phases.size} phases, finished=$finished)"
}

/** One case of h2spec's server run as the tool played it: [id], what the tool said ([verdict]) and its [connections]. */
public class H2Fixture internal constructor(
    public val id: CaseId.H2Spec,
    public val verdict: CaptureVerdict,
    public val connections: List<H2Connection>,
) {
    override fun toString(): String = "H2Fixture(${id.source}, $verdict, ${connections.size} connection(s))"
}

/** Why a fixture file could not be read. */
public sealed interface FixtureFault {
    /** No fixture of that name is in the kit. */
    public data object Missing : FixtureFault

    /** The file is a valid recording that says nothing of the tool that made it. */
    public data object NoProvenance : FixtureFault

    /** The file is a recording of facts, not a replayable one. */
    public data object NotReplayable : FixtureFault

    /** The recording file itself is damaged: [failure] says how, [at] where. */
    @Value
    public class Damaged(
        public val failure: String,
        public val at: String,
    ) : FixtureFault

    /** The file says one case ([said]) and its name another ([named]). */
    @Value
    public class WrongCase(
        public val said: String,
        public val named: String,
    ) : FixtureFault

    /** The file was made by [version] of the tool, not the one the kit pins. */
    @Value
    public class WrongTool(
        public val version: String,
    ) : FixtureFault

    /** An event of the layer the kit does not know, or a frame header that is not nine bytes: [what]. */
    @Value
    public class Malformed(
        public val what: String,
    ) : FixtureFault
}

/** A fixture file that could not be read, or whose lines do not say what the file name says. */
public class FixtureUnreadable(
    public val file: String,
    public val fault: FixtureFault,
) : IllegalStateException() {
    override fun toString(): String = "FixtureUnreadable($file: $fault)"
}

/** What a fixture file holds, before its events become phases. */
internal object H2FixtureReader {
    const val LAYER = "h2"
    const val IN = "in"
    const val OUT = "out"
    const val END = "end"

    fun read(
        file: String,
        bytes: ReadBuffer,
    ): ReadBack.Replayable {
        when (val back = RecordingFile.read(bytes, BufferFactory.managed())) {
            is ReadBack.Replayable -> return back
            is ReadBack.Unreadable -> throw FixtureUnreadable(file, FixtureFault.Damaged("${back.failure}", "${back.at}"))
            is ReadBack.ForReading -> throw FixtureUnreadable(file, FixtureFault.NotReplayable)
        }
    }

    /** The connections of [back], one per session, in the order the file names them. */
    fun connectionsOf(
        file: String,
        back: ReadBack.Replayable,
    ): List<H2Connection> {
        val order = ArrayList<String>()
        val byName = HashMap<String, MutableList<Event>>()
        for (r in back.recorder.recording().all) {
            val f = r.fact
            if (f !is LayerEvent || f.layerName != LAYER) continue
            val name = (f as ReplayFact).at.name
            if (name !in byName) order += name
            val kept = byName.getOrPut(name) { ArrayList() }
            kept +=
                when (f.event) {
                    IN -> Event.In(copyOf(f, 0))
                    OUT -> Event.Out(frameOf(file, copyOf(f, 0)))
                    END -> Event.End
                    else -> throw FixtureUnreadable(file, FixtureFault.Malformed("an event ${f.event}"))
                }
        }
        return order.map { connectionOf(file, byName.getValue(it)) }
    }

    private fun copyOf(
        event: LayerEvent,
        part: Int,
    ): PlatformBuffer {
        val size = event.call.partSize(part)
        val out = BufferFactory.managed().allocate(maxOf(size, 1).bytes)
        event.call.writePartTo(part, out)
        out.resetForRead()
        return out
    }

    private fun frameOf(
        file: String,
        header: PlatformBuffer,
    ): FrameSeen {
        if (header.limit() !=
            FrameSeen.HEADER
        ) {
            throw FixtureUnreadable(file, FixtureFault.Malformed("a frame header of ${header.limit()} bytes"))
        }

        fun at(i: Int) = header[i].toInt() and 0xFF
        val length = (at(0) shl 16) or (at(1) shl 8) or at(2)
        val stream = ((at(5) and 0x7F) shl 24) or (at(6) shl 16) or (at(7) shl 8) or at(8)
        return FrameSeen(at(3), at(4), stream, length)
    }

    private sealed interface Event {
        class In(
            val bytes: PlatformBuffer,
        ) : Event

        class Out(
            val frame: FrameSeen,
        ) : Event

        object End : Event
    }

    private fun connectionOf(
        file: String,
        events: List<Event>,
    ): H2Connection {
        var total = 0
        for (e in events) if (e is Event.In) total += e.bytes.limit()
        val all = BufferFactory.managed().allocate(maxOf(total, 1).bytes)
        for (e in events) if (e is Event.In) all.write(e.bytes, 0, e.bytes.limit())
        all.resetForRead()
        val helloLength = helloLengthOf(all, total)
        // Walk the events: a boundary falls before a chunk of the client's bytes that follows a frame of the server's, past the hello.
        val cuts = ArrayList<Int>()
        val awaits = ArrayList<MutableList<FrameSeen>>()
        var offset = 0
        var outsSince = 0
        var phaseOfLastIn = -1
        var ending = ClientEnding.Open
        val serverFrames = ArrayList<FrameSeen>()
        for (e in events) {
            when (e) {
                is Event.In -> {
                    val size = e.bytes.limit()
                    if (offset >= helloLength) {
                        if (outsSince > 0 && offset > helloLength) {
                            cuts += offset
                            awaits.add(ArrayList())
                        } else if (cuts.isEmpty() && awaits.isEmpty()) {
                            awaits.add(ArrayList())
                        }
                        phaseOfLastIn = awaits.size - 1
                    } else if (offset + size > helloLength) {
                        if (awaits.isEmpty()) awaits.add(ArrayList())
                        phaseOfLastIn = 0
                    }
                    offset += size
                    outsSince = 0
                }
                is Event.Out -> {
                    serverFrames += e.frame
                    outsSince++
                    if (phaseOfLastIn >= 0) awaits[phaseOfLastIn] += e.frame
                }
                Event.End -> ending = ClientEnding.Closed
            }
        }
        val bounds = listOf(helloLength) + cuts + listOf(total)
        val phases =
            (0 until bounds.size - 1).mapNotNull { i ->
                val from = bounds[i]
                val to = bounds[i + 1]
                if (to <= from) return@mapNotNull null
                val part = BufferFactory.managed().allocate((to - from).bytes)
                part.write(all, from, to - from)
                part.resetForRead()
                H2Phase(part, awaits.getOrElse(i) { emptyList() })
            }
        val hello = BufferFactory.managed().allocate(maxOf(helloLength, 1).bytes)
        if (helloLength > 0) hello.write(all, 0, helloLength)
        hello.resetForRead()
        return H2Connection(hello, phases, ending, serverFrames)
    }

    /** The preface, the client's SETTINGS and its ACK of ours when they lead; everything when the preface is not the preface. */
    private fun helloLengthOf(
        all: PlatformBuffer,
        total: Int,
    ): Int {
        if (total < PREFACE.length) return total
        for (i in PREFACE.indices) if (all[i].toInt() != PREFACE[i].code) return total
        var at = PREFACE.length

        fun frameEnd(from: Int): Int =
            if (from + FrameSeen.HEADER > total) {
                -1
            } else {
                val n =
                    ((all[from].toInt() and 0xFF) shl 16) or ((all[from + 1].toInt() and 0xFF) shl 8) or (all[from + 2].toInt() and 0xFF)
                if (from + FrameSeen.HEADER + n > total) -1 else from + FrameSeen.HEADER + n
            }
        val settingsEnd = frameEnd(at)
        if (settingsEnd < 0 || all[at + 3].toInt() != SETTINGS) return at
        at = settingsEnd
        val ackEnd = frameEnd(at)
        val isAck = ackEnd == at + FrameSeen.HEADER && all[at + 3].toInt() == SETTINGS && (all[at + 4].toInt() and 1) != 0
        return if (isAck) ackEnd else at
    }

    const val SETTINGS = 4
}
