@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.utf8Size
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.WireCode

/**
 * The layout of a `v10` file, in the order it is written:
 *
 * ```
 * socket-recording v10 REAL-BYTES do not share      one text line: the label (or FACTS, SCRUBBED or SYNTHETIC)
 * began 1766000000000                              wall clock, milliseconds since 1970; or: began unknown
 * case h2spec CaseId.H2Spec(...)                   only a SYNTHETIC file: five lines of [Provenance], and every SYNTHETIC file has them
 * tool h2spec v2.6.0 commit 70ac... sha256 157e...
 * licence MIT notice third-party/h2spec/LICENSE
 * plays-at h2-frames
 * verdict-at-capture passed
 * connections 2                                    one line each, in the order their sessions first appear in the body
 * connection http1-client/1 at api.shop.test:443   the protocol that can play it, and where it went (or: unknown)
 * connection mqtt5-client/1 unknown
 * facts 23 bytes 4096                              what the body holds: bounds for the reader, never trusted
 * cut none                                         or: cut <ns after the first fact> <why>
 * lacks nothing                                    or what its machines were given and it does not have ([Lack.word]), as in a file read from an older format
 * lost 12 3456                                     only when it was cut: the facts told after the cut, and the bytes in them
 * ---
 * <the facts>                                      binary: time since the fact before, kind, session, then the kind's fields
 * <8 bytes: checksum of all before><END\n>        the end mark: a file without it was cut
 * ```
 */
internal object RecordingWriter {
    const val SEPARATOR = "---"
    const val END_MARK = "END\n"
    const val CHECKSUM_BYTES = 8

    /** FNV-1a over bytes, 64 bits. */
    fun fold(
        hash: Long,
        b: Int,
    ): Long = (hash xor (b.toLong() and 0xff)) * FNV_PRIME

    const val FNV_BASIS: Long = -3750763034362895579L
    private const val FNV_PRIME: Long = 0x100000001b3L

    fun real(
        recording: Recording<out Replayable>,
        memory: BufferFactory,
        connections: Connections,
        began: Began,
        label: RecordingLabel,
        provenance: ToolSource,
    ): PlatformBuffer {
        if ((label == RecordingLabel.Synthetic) != (provenance is ToolSource.Named)) {
            throw SyntheticRefused("a file is synthetic exactly when it says where its bytes came from")
        }
        if (label == RecordingLabel.Synthetic && began != Began.Unknown) throw SyntheticRefused("a synthetic file keeps no wall clock")
        val facts = recording.all.filter { it.fact is ReplayFact }
        var held = 0L
        val sessions = LinkedHashSet<String>()
        for (r in facts) {
            val f = r.fact
            if (f is HoldsBytes) held += f.held.inWholeBytes
            sessions.add((f as ReplayFact).at.name)
        }
        // The first fact is the file's time zero: the clock the recorder read (the machine's uptime) is not in the file.
        val base = facts.firstOrNull()?.at?.raw ?: 0L
        val cut =
            when (val h = recording.handed) {
                Handed.Whole -> "cut none"
                is Handed.CutAt -> "cut ${maxOf(0L, h.time.raw - base)} ${h.why.toString().replace('\n', ' ').replace('\r', ' ')}"
            }
        val lost =
            when (val h = recording.handed) {
                Handed.Whole -> ""
                is Handed.CutAt -> "lost ${h.lost.facts} ${h.lost.bytes}\n"
            }
        val lines = StringBuilder()
        for (name in sessions) {
            val c = connections.of(Where.Session(name))
            lines.append("connection ").append(c.protocol).append(' ')
            when (val o = c.origin) {
                Origin.Unknown -> lines.append("unknown")
                is Origin.At -> lines.append("at ").append(o.address)
            }
            lines.append('\n')
        }
        val start =
            when (began) {
                Began.Unknown -> "unknown"
                is Began.At -> began.epochMillis.toString()
            }
        val head =
            "${RecordingFile.PREFIX}${RecordingFile.VERSION} ${label.line}\nbegan $start\n" +
                "${if (provenance is ToolSource.Named) provenance.provenance.lines() else ""}connections ${sessions.size}\n$lines" +
                "facts ${facts.size} bytes $held\n$cut\n${recording.lacks.line()}\n$lost$SEPARATOR\n"
        val counter = FileCounter()
        Body(counter, base).facts(facts)
        val bodySize = counter.size
        val total = head.utf8Size().toLong() + bodySize + CHECKSUM_BYTES + END_MARK.length
        if (total >= Int.MAX_VALUE) throw RecordingTooLarge(total)
        val out = memory.allocate(total.toInt().bytes)
        try {
            out.writeText(head)
            Body(FileInto(out), base).facts(facts)
            // The checksum covers the whole file before it, text lines too: a changed machine name is damage.
            var hash = FNV_BASIS
            for (i in 0 until out.position()) hash = fold(hash, out[i].toInt())
            for (i in 0 until 8) out.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
            out.writeText(END_MARK)
            out.resetForRead()
            return out
        } catch (e: Throwable) {
            out.freeNativeMemory()
            throw e
        }
    }

    fun facts(
        recording: Recording<*>,
        memory: BufferFactory,
    ): PlatformBuffer {
        val lines =
            recording.all.map {
                it
                    .toString()
                    .replace("\\", "\\\\")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
            }
        val head = "${RecordingFile.PREFIX}${RecordingFile.VERSION} ${RecordingLabel.Facts.line}\n"
        val tail = "end ${lines.size}\n"
        var total = head.utf8Size().toLong() + tail.utf8Size()
        for (l in lines) total += l.utf8Size() + 1
        if (total >= Int.MAX_VALUE) throw RecordingTooLarge(total)
        val out = memory.allocate(total.toInt().bytes)
        try {
            out.writeText(head)
            for (l in lines) {
                out.writeText(l)
                out.writeByte('\n'.code.toByte())
            }
            out.writeText(tail)
            out.resetForRead()
            return out
        } catch (e: Throwable) {
            out.freeNativeMemory()
            throw e
        }
    }
}

/** Where a body goes: counted first, to make the buffer exactly as large as the file, then written into it. */
internal abstract class FileSink {
    abstract fun byte(v: Int)

    abstract fun content(
        size: Int,
        fill: (WriteBuffer) -> Unit,
    )

    /** An unsigned variable-length integer, seven bits at a time, low first; a negative [value] takes ten bytes. */
    fun varint(value: Long) {
        var x = value
        while (true) {
            val low = (x and 0x7f).toInt()
            x = x ushr 7
            if (x == 0L) {
                byte(low)
                return
            }
            byte(low or 0x80)
        }
    }

    fun fixed64(value: Long) {
        for (i in 0 until 8) byte(((value ushr (8 * i)) and 0xff).toInt())
    }

    fun text(value: String) {
        val size = value.utf8Size()
        varint(size.toLong())
        content(size) { it.writeText(value) }
    }

    fun endCode(code: EndCode) {
        when (code) {
            EndCode.None -> byte(0)
            is WireCode -> {
                byte(1)
                varint(code.wire)
            }
        }
    }
}

internal class FileCounter : FileSink() {
    var size = 0L
        private set

    override fun byte(v: Int) {
        size++
    }

    override fun content(
        size: Int,
        fill: (WriteBuffer) -> Unit,
    ) {
        this.size += size
    }
}

internal class FileInto(
    private val out: WriteBuffer,
) : FileSink() {
    override fun byte(v: Int) {
        out.writeByte(v.toByte())
    }

    override fun content(
        size: Int,
        fill: (WriteBuffer) -> Unit,
    ) {
        val before = out.position()
        fill(out)
        if (out.position() - before != size) throw RecordingMiscounted(out.position() - before, size)
    }
}
