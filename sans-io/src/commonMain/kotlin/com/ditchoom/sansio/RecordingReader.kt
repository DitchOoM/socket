@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.RawCode
import kotlin.time.Duration.Companion.nanoseconds

/** The file is wrong in a way its checksum did not tell: [why]. */
internal class Damage(
    val why: String,
) : RuntimeException(why)

/** The file's own sizes are past what the reader may hold. */
internal class TooBig(
    val what: String,
) : RuntimeException(what)

/** A reader of a file's bytes at [at], never past [end], however a file lies. */
internal class Cursor(
    val buf: ReadBuffer,
    var at: Int,
    val end: Int,
) {
    fun remaining(): Int = end - at

    fun byte(): Int {
        if (at >= end) throw Damage("a fact ends past the end of the body")
        return buf[at++].toInt() and 0xff
    }

    fun varint(): Long {
        var shift = 0
        var result = 0L
        while (true) {
            val b = byte()
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
            if (shift > 63) throw Damage("a number longer than ten bytes")
        }
    }

    fun int(): Int {
        val v = varint()
        if (v < 0 || v > Int.MAX_VALUE) throw Damage("a number out of range: $v")
        return v.toInt()
    }

    /** A length of bytes that follow: never more than are left. */
    fun size(): Int {
        val v = int()
        if (v > remaining()) throw Damage("a size of $v with ${remaining()} bytes left")
        return v
    }

    /** A count of things that each take at least one byte: never more than bytes are left. */
    fun count(): Int = size()

    fun fixed64(): Long {
        var r = 0L
        for (i in 0 until 8) r = r or (byte().toLong() shl (8 * i))
        return r
    }

    fun text(): String {
        val n = size()
        if (n > MAX_TEXT) throw TooBig("a text of $n bytes")
        if (n == 0) return ""
        val s = buf.viewed(at, n) { it.readText(n) }
        at += n
        return s
    }

    fun wire(): Long {
        val v = varint()
        if (v !in 0..RawCode.MAX) throw Damage("a code out of range: $v")
        return v
    }

    fun endCode(): EndCode =
        when (val tag = byte()) {
            0 -> EndCode.None
            1 -> RawCode(wire())
            else -> throw Damage("an end code of kind $tag")
        }

    companion object {
        const val MAX_TEXT = 64 * 1024
    }
}

/**
 * Reads a file ([RecordingFile.read]): first the lines of text, then the end mark and checksum (so a cut or damaged file is
 * refused before a fact is made), then the facts, each size checked against what is left. A recording that is made is given
 * back whole when any later fact is wrong.
 */
internal class RecordingReader(
    private val bytes: ReadBuffer,
    private val memory: BufferFactory,
    private val limits: ReadLimits,
) {
    private val start = bytes.position()
    private val end = bytes.limit()
    private var at = start

    /** Bounded by the file: each piece is no larger than the bytes it is read from. */
    private val pieces = KeptPieces(memory, PieceBudget.Unbounded)

    fun read(): ReadBack =
        try {
            readFile()
        } catch (e: Damage) {
            ReadBack.Unreadable((at - start).toLong(), ReadFailure.Damaged(e.why))
        } catch (e: TooBig) {
            ReadBack.Unreadable((at - start).toLong(), ReadFailure.TooLarge(e.what))
        } catch (e: Exception) {
            // Whatever else a wrong file did to a decoder (a text that was not text): a file that is wrong, not a crash.
            ReadBack.Unreadable((at - start).toLong(), ReadFailure.Damaged("${e::class.simpleName}"))
        } finally {
            pieces.shut()
        }

    private fun readFile(): ReadBack {
        val first =
            when (val l = line(RecordingFile.MAX_LINE)) {
                is Line.Found -> l.text
                Line.Absent -> return notOrCut(start)
            }
        if (!first.startsWith(RecordingFile.PREFIX)) return ReadBack.Unreadable(0, ReadFailure.NotARecording)
        val rest = first.removePrefix(RecordingFile.PREFIX)
        val version = rest.substringBefore(' ')
        val format = (RecordingFile.OLDEST..RecordingFile.VERSION).filter { it.toString() == version }
        if (format.isEmpty()) return ReadBack.Unreadable(0, ReadFailure.UnknownVersion(version.take(MAX_VERSION)))
        val label = rest.substringAfter(' ', "")
        val known = RecordingLabel.named(label)
        return if (known == RecordingLabel.Facts) facts() else real(known, format.single())
    }

    /** No end of the first line: a cut file if what is there is the start of a recording's, else not one. */
    private fun notOrCut(from: Int): ReadBack {
        val have = minOf(end - from, RecordingFile.PREFIX.length)
        for (i in 0 until have) {
            if (bytes[from + i].toInt().toChar() !=
                RecordingFile.PREFIX[i]
            ) {
                return ReadBack.Unreadable(0, ReadFailure.NotARecording)
            }
        }
        return if (end - from <
            RecordingFile.MAX_LINE
        ) {
            ReadBack.Unreadable(0, ReadFailure.CutShort)
        } else {
            ReadBack.Unreadable(0, ReadFailure.NotARecording)
        }
    }

    /** The text up to a newline within [max] bytes, moving past it; [Line.Absent] when there is none. */
    private fun line(max: Int): Line {
        val limit = minOf(end, at + max + 1)
        var i = at
        while (i < limit && bytes[i] != NEWLINE) i++
        if (i >= limit) return Line.Absent
        val text = if (i == at) "" else bytes.viewed(at, i - at) { it.readText(i - at) }
        at = i + 1
        return Line.Found(text)
    }

    private sealed interface Line {
        class Found(
            val text: String,
        ) : Line

        object Absent : Line
    }

    private fun mustLine(): String =
        when (val l = line(RecordingFile.MAX_LINE)) {
            is Line.Found -> l.text
            Line.Absent -> throw Cut()
        }

    private class Cut : RuntimeException()

    // ── facts files ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun facts(): ReadBack {
        val lines = ArrayList<String>()
        while (true) {
            val text =
                when (val l = line(MAX_FACT_LINE)) {
                    is Line.Found -> l.text
                    Line.Absent ->
                        return if (end - at >= MAX_FACT_LINE) {
                            throw TooBig("a line of ${end - at} bytes")
                        } else {
                            ReadBack.Unreadable((at - start).toLong(), ReadFailure.CutShort)
                        }
                }
            if (text.startsWith("end ") && text.length < END_LINE_MAX) {
                val n = text.substring(4).toLongOrNull() ?: throw Damage("the end line")
                if (n != lines.size.toLong()) throw Damage("the end line counts $n lines, there are ${lines.size}")
                if (at != end) throw Damage("bytes after the end line")
                return ReadBack.ForReading(lines)
            }
            if (lines.size >= limits.maxLines) throw TooBig("more than ${limits.maxLines} lines")
            lines.add(unescape(text))
        }
    }

    private fun unescape(text: String): String {
        if ('\\' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            if (c != '\\') {
                out.append(c)
                continue
            }
            if (i >= text.length) throw Damage("a line ends inside an escape")
            when (text[i++]) {
                '\\' -> out.append('\\')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                else -> throw Damage("an escape of a line")
            }
        }
        return out.toString()
    }

    // ── real bytes ───────────────────────────────────────────────────────────────────────────────────────────────────

    private fun real(
        label: RecordingLabel,
        format: Int,
    ): ReadBack {
        val began: Began
        val header: Header
        var provenance: ToolSource = ToolSource.None
        try {
            began = began(mustLine())
            var next = mustLine()
            if (next.startsWith("case ")) {
                provenance = ToolSource.Named(Provenance.read(listOf(next, mustLine(), mustLine(), mustLine(), mustLine())))
                next = mustLine()
            }
            if ((label == RecordingLabel.Synthetic) != (provenance is ToolSource.Named)) {
                throw Damage("a file is synthetic exactly when it says where its bytes came from")
            }
            if (label == RecordingLabel.Synthetic && began != Began.Unknown) throw Damage("a synthetic file keeps no wall clock")
            val count = counted(next, "connections ")
            val listed = ArrayList<Pair<String, Origin>>(minOf(count, SMALL))
            repeat(count) { listed += connection(mustLine()) }
            header = Header.of(mustLine(), mustLine(), listed, format, ::mustLine)
            if (mustLine() != RecordingWriter.SEPARATOR) throw Damage("no separator after the header")
        } catch (e: Cut) {
            return ReadBack.Unreadable((at - start).toLong(), ReadFailure.CutShort)
        }
        val tail = RecordingWriter.CHECKSUM_BYTES + RecordingWriter.END_MARK.length
        if (end - at < tail) return ReadBack.Unreadable((end - start).toLong(), ReadFailure.CutShort)
        val mark = end - RecordingWriter.END_MARK.length
        for (i in RecordingWriter.END_MARK.indices) {
            if (bytes[mark + i].toInt().toChar() !=
                RecordingWriter.END_MARK[i]
            ) {
                return ReadBack.Unreadable((end - start).toLong(), ReadFailure.CutShort)
            }
        }
        val bodyEnd = end - tail
        var hash = RecordingWriter.FNV_BASIS
        for (i in start until bodyEnd) hash = RecordingWriter.fold(hash, bytes[i].toInt())
        var written = 0L
        for (i in 0 until 8) written = written or ((bytes[bodyEnd + i].toLong() and 0xff) shl (8 * i))
        if (written != hash) throw Damage("the checksum is wrong")
        val body = bodyEnd - at
        if (header.facts > limits.maxFacts) throw TooBig("${header.facts} facts")
        if (header.facts.toLong() * MIN_FACT > body) throw Damage("${header.facts} facts do not fit $body bytes")
        if (header.held > body) throw Damage("${header.held} held bytes do not fit $body bytes")
        if (header.connections.size > header.facts) throw Damage("more connections than facts")
        val budget = header.facts.toLong() * Recorder.ENTRY_BYTES + header.held
        // A recorder's budget is a whole number of entries: rounded up, so the last fact has room.
        val recorder =
            Recorder.readBack(
                ((budget + Recorder.ENTRY_BYTES - 1) / Recorder.ENTRY_BYTES * Recorder.ENTRY_BYTES).bytes,
                header.cut,
                header.lacks,
            )
        try {
            val c = Cursor(bytes, at, bodyEnd)
            val newestKind = FactKind.newestIn(format)
            val links = RecordingLinks(format)
            val names = ArrayList<Where.Session>()
            var time = 0L
            for (i in 0 until header.facts) {
                time += unzigzag(c.varint())
                val kind = c.byte()
                if (kind > newestKind) throw Damage("a fact of kind $kind, which the file's version does not have")
                val fact = fact(c, format, kind, session(c, names, header.connections.size), Nanos(time), links)
                recorder.add(Nanos(time), fact)
            }
            if (c.at != bodyEnd) throw Damage("${bodyEnd - c.at} bytes after the last fact")
            if (names.size != header.connections.size) {
                throw Damage("${names.size} sessions, the header lists ${header.connections.size} connections")
            }
            val kept = recorder.recording()
            if (kept.all.size != header.facts ||
                recorder.used.inWholeBytes != budget
            ) {
                throw Damage(
                    "the facts do not add up to the header: ${kept.all.size} of ${header.facts}, ${recorder.used.inWholeBytes} of $budget bytes",
                )
            }
            val cut = header.cut
            if (cut is Handed.CutAt) recorder.cut(cut.time)
            val connections =
                try {
                    Connections.of(
                        names.mapIndexed {
                            i,
                            name,
                            ->
                            RecordedConnection(name, header.connections[i].first, header.connections[i].second)
                        },
                    )
                } catch (e: ConnectionInvalid) {
                    throw Damage("a connection that is not valid: ${e.what}")
                }
            if (label == RecordingLabel.Synthetic && (0 until connections.size).any { connections[it].origin != Origin.Unknown }) {
                throw Damage("a synthetic file names an address")
            }
            return ReadBack.Replayable(connections, began, label, recorder, provenance)
        } catch (e: Throwable) {
            recorder.release()
            throw e
        }
    }

    private fun counted(
        line: String,
        prefix: String,
    ): Int {
        if (!line.startsWith(prefix)) throw Damage("no ${prefix.trim()} line")
        return line.removePrefix(prefix).toIntOrNull()?.takeIf { it in 0..limits.maxFacts } ?: throw Damage("the ${prefix.trim()} count")
    }

    private fun began(line: String): Began {
        if (!line.startsWith("began ")) throw Damage("no began line")
        val text = line.removePrefix("began ")
        if (text == "unknown") return Began.Unknown
        val millis = text.toLongOrNull()?.takeIf { it >= 0 && it.toString() == text } ?: throw Damage("the start time")
        return Began.At(millis)
    }

    private fun connection(line: String): Pair<String, Origin> {
        val p = line.split(' ', limit = 4)
        if (p.size < 3 || p[0] != "connection") throw Damage("a connection line")
        val origin =
            when (p[2]) {
                "unknown" -> if (p.size == 3) Origin.Unknown else throw Damage("a connection line")
                "at" -> if (p.size == 4) Origin.At(p[3]) else throw Damage("a connection line")
                else -> throw Damage("a connection line")
            }
        return p[1] to origin
    }

    private class Header(
        val facts: Int,
        val held: Long,
        val connections: List<Pair<String, Origin>>,
        val cut: Handed,
        val lacks: Lacks,
    ) {
        companion object {
            /** [more] reads the next line, for what the file's [format] says after its cut. */
            fun of(
                counts: String,
                cut: String,
                connections: List<Pair<String, Origin>>,
                format: Int,
                more: () -> String,
            ): Header {
                val p = counts.split(' ')
                if (p.size != 4 || p[0] != "facts" || p[2] != "bytes") throw Damage("the counts line")
                val facts = p[1].toIntOrNull()?.takeIf { it >= 0 } ?: throw Damage("a count of facts")
                val held = p[3].toLongOrNull()?.takeIf { it >= 0 } ?: throw Damage("a count of bytes")
                val said = Lacks.saidIn(format)
                val lacks = if (said) Lacks.told(Lacks.read(more()), format) else Lacks.ofFormat(format)
                if (cut == "cut none") return Header(facts, held, connections, Handed.Whole, lacks)
                val c = cut.split(' ', limit = 3)
                if (c.size != 3 || c[0] != "cut") throw Damage("the cut line")
                val time = c[1].toLongOrNull()?.takeIf { it >= 0 } ?: throw Damage("the time of the cut")
                val lost = if (said) lost(more()) else Lost.Nothing
                return Header(facts, held, connections, Handed.CutAt(Nanos(time), CutWhy.ReadBack(c[2]), lost), lacks)
            }

            private fun lost(line: String): Lost {
                val p = line.split(' ')
                if (p.size != 3 || p[0] != "lost") throw Damage("the lost line")
                val facts = p[1].toLongOrNull()?.takeIf { it >= 0 } ?: throw Damage("a count of lost facts")
                val bytes = p[2].toLongOrNull()?.takeIf { it >= 0 } ?: throw Damage("a count of lost bytes")
                return Lost(facts, bytes)
            }
        }
    }

    private fun fact(
        c: Cursor,
        format: Int,
        kind: Int,
        at: Where.Session,
        stamp: Nanos,
        links: RecordingLinks,
    ): ReplayFact =
        when (kind) {
            FactKind.LINK_OPENED -> LinkOpened(at, links.of(c, at, kind), moment(c, stamp), RungName(c.text()))
            FactKind.ARRIVED -> arrived(c, at, links.of(c, at, kind), moment(c, stamp))
            FactKind.FLUSH_BEGAN -> FlushBegan(at, links.of(c, at, kind), moment(c, stamp))
            FactKind.ROOM_GIVEN -> RoomGiven(at, links.of(c, at, kind), c.int())
            FactKind.LINK_ANSWERED -> LinkAnswered(at, links.of(c, at, kind), c.varint(), put(c.byte()))
            FactKind.LINK_ENDED -> LinkEnded(at, links.of(c, at, kind), moment(c, stamp), FailureCodec.read(c, format))
            FactKind.DIAL_ANSWERED -> DialAnswered(at, moment(c, stamp), FailureCodec.read(c, format))
            FactKind.RESERVED -> Reserved(at, c.varint())
            FactKind.SUBMITTED -> submitted(c, at)
            FactKind.ABANDONED -> Abandoned(at, c.varint(), settle(c.byte()))
            FactKind.REDIAL_DECIDED ->
                RedialDecided(
                    at,
                    when (val case = c.byte()) {
                        DecisionCase.GIVE_UP -> ReconnectDecision.GiveUp
                        DecisionCase.RETRY_AT -> ReconnectDecision.retryAt(moment(c, stamp))
                        else -> throw Damage("a decision to dial again of kind $case")
                    },
                )
            FactKind.CLOSE_ASKED -> CloseAsked(at, c.varint().nanoseconds, c.endCode())
            FactKind.RELEASED -> Released(at, links.of(c, at, kind), c.int(), c.varint())
            FactKind.WANTED -> Wanted(at, links.of(c, at, kind), want(c))
            FactKind.FLUSH_ENDED -> FlushEnded(at, links.of(c, at, kind), c.int(), c.int(), c.int(), c.fixed64(), next(c, stamp))
            FactKind.UPLOAD_SENT -> uploadSent(c, at)
            FactKind.UPLOAD_ENDED -> UploadEnded(at, c.varint(), trailers(c))
            FactKind.UPLOAD_REFUSED -> UploadRefused(at, c.varint(), c.int(), c.int() - 1)
            FactKind.MESSAGE_HANDLED -> MessageHandled(at, c.int(), c.varint(), settlement(c.byte()))
            FactKind.RANDOM_USED -> randomUsed(c, at)
            FactKind.BYTES_SENT -> bytesSent(c, at, links.of(c, at, kind))
            FactKind.LAYER_EVENT -> LayerEvent(at, callParts(c))
            FactKind.QUEUED_CANCELLED -> QueuedCancelled(at, c.varint(), queuedCancel(c.byte()))
            FactKind.STORE_ANSWERED -> StoreAnswered(at, c.varint(), settlement(c.byte()))
            FactKind.OFFLINE_BEGAN -> OfflinePassBegan(at, moment(c, stamp), c.int(), places(c, format))
            FactKind.OFFLINE_ENDED -> OfflinePassEnded(at, c.int())
            FactKind.CALLS_TAKEN -> CallsTaken(at, links.of(c, at, kind), c.int(), places(c, format))
            FactKind.CLOSE_SEEN -> CloseSeen(at, links.of(c, at, kind), c.varint().nanoseconds, c.endCode())
            FactKind.LEAVING -> Leaving(at, c.varint())
            FactKind.READS_STARVED -> ReadsStarved(at, links.of(c, at, kind))
            else -> throw Damage("a fact of kind $kind")
        }

    private fun places(
        c: Cursor,
        format: Int,
    ): TakenPlaces {
        if (!Lacks.saidIn(format)) return TakenPlaces.None
        val count = c.count()
        if (count == 0) return TakenPlaces.None
        return TakenPlaces(
            LongArray(count) {
                c.varint().also { word ->
                    if (!TakenPlaces.isWord(word)) throw Damage("a taken place of $word")
                }
            },
        )
    }

    /** A clock reading a fact holds: none (zero), or its difference to the fact's own time. */
    private fun moment(
        c: Cursor,
        stamp: Nanos,
    ): Nanos {
        val v = c.varint()
        return if (v == 0L) Nanos(0) else Nanos(stamp.raw + unzigzag(v - 1))
    }

    private fun session(
        c: Cursor,
        names: MutableList<Where.Session>,
        connections: Int,
    ): Where.Session {
        val index = c.int()
        if (index < names.size) return names[index]
        if (index != names.size) throw Damage("a session numbered $index before $index sessions were named")
        if (index >= connections) throw Damage("a session numbered $index, the header lists $connections connections")
        val named = Where.Session(c.text())
        names.add(named)
        return named
    }

    private fun arrived(
        c: Cursor,
        at: Where.Session,
        link: LinkNumber,
        now: Nanos,
    ): Arrived {
        val mark = mark(c.int())
        val kept = c.int()
        val size = c.size()
        if (size == 0) return Arrived(at, link, now, mark, kept, EMPTY, 0)
        val copy = copy(c, size)
        return Arrived(at, link, now, mark, kept, copy, size)
    }

    private fun uploadSent(
        c: Cursor,
        at: Where.Session,
    ): UploadSent {
        val seq = c.varint()
        val size = c.size()
        if (size == 0) throw Damage("a piece of no bytes")
        return UploadSent(at, seq, copy(c, size), size)
    }

    private fun randomUsed(
        c: Cursor,
        at: Where.Session,
    ): RandomUsed {
        val size = c.size()
        if (size == 0) throw Damage("a draw of no bytes")
        return RandomUsed(at, copy(c, size), size)
    }

    private fun bytesSent(
        c: Cursor,
        at: Where.Session,
        link: LinkNumber,
    ): BytesSent {
        val size = c.size()
        if (size == 0) return BytesSent(at, link, EMPTY, 0)
        return BytesSent(at, link, copy(c, size), size)
    }

    private fun trailers(c: Cursor): KeptFields {
        val count = c.count()
        if (count == 0) return KeptFields.None
        val names = ArrayList<FieldName>(minOf(count, SMALL))
        val chunks = ArrayList<PlatformBuffer>(minOf(count, SMALL))
        try {
            repeat(count) {
                names += FieldName(c.text())
                val size = c.size()
                val chunk = pieces.room(size)
                chunks += chunk
                chunk.write(c.buf, c.at, size)
                chunk.resetForRead()
                c.at += size
            }
        } catch (e: Throwable) {
            for (chunk in chunks) chunk.freeNativeMemory()
            throw e
        }
        return KeptFields.of(names, chunks)
    }

    private fun settlement(raw: Int): Settlement =
        when (raw) {
            Settlement.Done.raw -> Settlement.Done
            Settlement.Abandoned.raw -> Settlement.Abandoned
            else -> throw Damage("a settlement of $raw")
        }

    private fun queuedCancel(raw: Int): QueuedCancel =
        when (raw) {
            CancelCase.CANCELLED -> QueuedCancel.Cancelled
            CancelCase.LANE_WAS_FASTER -> QueuedCancel.LaneWasFaster
            else -> throw Damage("the answer of a cancel of $raw")
        }

    private fun submitted(
        c: Cursor,
        at: Where.Session,
    ): Submitted {
        val seq = c.varint()
        return Submitted(at, seq, callParts(c))
    }

    private fun callParts(c: Cursor): CallParts {
        val kind = c.text()
        val numbers = ArrayList<Long>(minOf(c.remaining(), SMALL))
        repeat(c.count()) { numbers.add(c.varint()) }
        val parts = ArrayList<ByteSegments>(minOf(c.remaining(), SMALL))
        try {
            repeat(c.count()) { parts.add(copy(c, c.size())) }
        } catch (e: Throwable) {
            for (p in parts) p.close()
            throw e
        }
        return if (kind.isEmpty() && numbers.isEmpty() && parts.isEmpty()) CallParts.None else CallParts(kind, numbers, parts)
    }

    /** [size] bytes of the file from the cursor, copied into this reader's memory; they were checked to be there. */
    private fun copy(
        c: Cursor,
        size: Int,
    ): ByteSegments {
        val copy = pieces.room(size)
        copy.write(c.buf, c.at, size)
        copy.resetForRead()
        c.at += size
        return byteSegmentsOfChunk(copy)
    }

    private fun mark(raw: Int): Mark =
        when (raw) {
            Mark.None.raw -> Mark.None
            Mark.EndOfMessage.raw -> Mark.EndOfMessage
            Mark.Finished.raw -> Mark.Finished
            else -> throw Damage("a mark of $raw")
        }

    private fun put(raw: Int): Put =
        when (raw) {
            Put.Taken.raw -> Put.Taken
            Put.Full.raw -> Put.Full
            else -> throw Damage("a put of $raw")
        }

    private fun settle(raw: Int): Settle =
        when (raw) {
            Settle.Settled.raw -> Settle.Settled
            Settle.AlreadySettled.raw -> Settle.AlreadySettled
            Settle.Superseded.raw -> Settle.Superseded
            else -> throw Damage("a settle of $raw")
        }

    private fun want(c: Cursor): Want =
        when (val case = c.byte()) {
            WantCase.MORE -> Want.More
            WantCase.AT_LEAST -> Want.atLeast(c.varint().also { if (it < 1 || it > RawCode.MAX) throw Damage("a want of $it bytes") }.bytes)
            WantCase.HOLD -> Want.Hold
            WantCase.STOP -> Want.stop(c.endCode())
            else -> throw Damage("a want of kind $case")
        }

    private fun next(
        c: Cursor,
        stamp: Nanos,
    ): Next =
        when (val case = c.byte()) {
            NextCase.IDLE -> Next.Idle
            NextCase.WAKE_AT -> Next.wakeAt(moment(c, stamp))
            NextCase.REOFFER -> Next.Reoffer
            NextCase.ABORT -> Next.abort(c.endCode())
            else -> throw Damage("a next of kind $case")
        }

    private companion object {
        const val NEWLINE: Byte = 10
        const val MAX_FACT_LINE = 64 * 1024
        const val END_LINE_MAX = 32
        const val MAX_VERSION = 16
        const val MIN_FACT = 3
        const val SMALL = 16

        /** What an arrival of no new bytes holds: no segments (a size of 0 never reads or closes it). */
        val EMPTY: ByteSegments = byteSegmentsOf(0L)
    }
}
