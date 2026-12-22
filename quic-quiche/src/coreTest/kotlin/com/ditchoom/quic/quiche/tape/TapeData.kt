package com.ditchoom.quic.quiche.tape

/** One recorded call, read in place from a tape's words. */
internal class TapeRecord(
    private val words: LongArray,
    private val at: Int,
) {
    val op: Int get() = (words[at] and 0xFFF).toInt()
    val argCount: Int get() = ((words[at] ushr 12) and 0xFF).toInt()
    val answerCount: Int get() = ((words[at] ushr 20) and 0xFF).toInt()
    val threw: Boolean get() = (words[at] ushr 28) and 1L != 0L
    val thread: Long get() = words[at + 1] and Tape.THREAD_MASK
    private val segmentWords: Int get() = (words[at + 1] ushr 32).toInt()

    /** The word after this record. */
    val end: Int get() = at + Tape.HEADER_WORDS + argCount + segmentWords + answerCount

    fun arg(i: Int): Long = words[at + Tape.HEADER_WORDS + i]

    fun answer(i: Int): Long = words[at + Tape.HEADER_WORDS + argCount + segmentWords + i]

    /** One segment: [kind] ([SegmentKind]), the argument [param] it belongs to, and its bytes. */
    class Segment(
        val kind: Int,
        val param: Int,
        val bytes: ByteArray,
    )

    fun segments(): List<Segment> {
        val out = ArrayList<Segment>()
        var i = at + Tape.HEADER_WORDS + argCount
        val stop = i + segmentWords
        while (i < stop) {
            val head = words[i++]
            val kind = (head and 0xF).toInt()
            val param = ((head ushr 4) and 0xFF).toInt()
            val n = (head ushr 12).toInt()
            val bytes = ByteArray(n)
            var w = 0
            while (w * 8 < n) {
                val v = words[i++]
                for (b in 0 until 8) {
                    val index = w * 8 + b
                    if (index < n) bytes[index] = (v ushr (8 * b)).toByte()
                }
                w++
            }
            out += Segment(kind, param, bytes)
        }
        return out
    }
}

/**
 * A tape as read from a file or taken from a recording: its header lines and its words. A test that made several apis has a tape for
 * each; the file holds them one after the other, and [tapes] gives them apart.
 */
internal class TapeData(
    val header: Map<String, String>,
    val words: LongArray,
) {
    /** The records, in order. */
    fun records(): List<TapeRecord> {
        val out = ArrayList<TapeRecord>()
        var at = 0
        while (at < words.size) {
            val record = TapeRecord(words, at)
            out += record
            at = record.end
        }
        return out
    }

    /** The tapes of this file, in the order the test made their apis, each with the header lines that are its own. */
    fun tapes(): List<TapeData> {
        val sizes = header["words"]?.split(',')?.map { it.toInt() } ?: return listOf(this)
        val cuts = header["cut"].orEmpty().split(',')
        val losses = header["lost"].orEmpty().split(',')
        var at = 0
        return sizes.mapIndexed { i, size ->
            val own = header + mapOf("cut" to cuts.getOrElse(i) { "false" }, "lost" to losses.getOrElse(i) { "0" })
            TapeData(own - "words", words.copyOfRange(at, at + size)).also { at += size }
        }
    }

    /** Whether the tape was cut at its cap: it holds the start of its connections, and what came after is lost. */
    val cut: Boolean get() = header["cut"] == "true"

    /** The choices of what ran next that the tape holds, in order; none for a simulation that went by its stated order. */
    fun turns(): List<Int> = records().filter { it.op == TapeIoOp.TURN }.map { it.answer(0).toInt() }

    /** The order of the calls as one number: which calls were made, one after the other, whatever they carried. Equal for two runs that did the same. */
    fun order(): Long = records().fold(0L) { sum, record -> sum * ORDER_FACTOR + record.op + 1 }

    /** Why this tape cannot be replayed, or an empty string when it can. */
    fun refusal(): String =
        when {
            header["overlapped"].orEmpty().contains("true") ->
                "two threads were inside the tape's interfaces at once: the order of its calls is not one connection's order"
            records().any { it.op == TapeOp.connSetKeylogPath } ->
                "quiche wrote its keys to a file the test read back: no tape holds what a file held"
            else -> ""
        }

    /** The file: the header as `key=value` lines after the magic line, a blank line, then the words, little endian. */
    fun encode(): ByteArray {
        val text = StringBuilder(MAGIC).append('\n')
        for ((k, v) in header) {
            text
                .append(k)
                .append('=')
                .append(v.replace('\n', ' '))
                .append('\n')
        }
        text.append('\n')
        val head = text.toString().encodeToByteArray()
        val out = ByteArray(head.size + words.size * 8)
        head.copyInto(out)
        var o = head.size
        for (w in words) {
            for (b in 0 until 8) out[o++] = (w ushr (8 * b)).toByte()
        }
        return out
    }

    companion object {
        /** The file of a test's [tapes], under [header]'s lines. */
        fun of(
            header: Map<String, String>,
            tapes: List<Tape>,
        ): TapeData {
            val words = tapes.map { it.snapshot() }
            val own =
                mapOf(
                    "calls" to tapes.joinToString(",") { it.calls.toString() },
                    "words" to words.joinToString(",") { it.size.toString() },
                    "cut" to tapes.joinToString(",") { it.cut.toString() },
                    "lost" to tapes.joinToString(",") { it.lost.toString() },
                    "overlapped" to tapes.joinToString(",") { it.overlapped.toString() },
                    "capBytes" to TAPE_CAP_BYTES.toString(),
                )
            val all = LongArray(words.sumOf { it.size })
            var at = 0
            for (w in words) {
                w.copyInto(all, at)
                at += w.size
            }
            return TapeData(header + own, all)
        }

        const val MAGIC = "QTAPE1"
        private const val ORDER_FACTOR = 1_000_003L

        fun decode(file: ByteArray): TapeData {
            var i = 0
            val lines = ArrayList<String>()
            while (true) {
                val start = i
                while (file[i] != '\n'.code.toByte()) i++
                val line = file.decodeToString(start, i)
                i++
                if (line.isEmpty()) break
                lines += line
            }
            check(lines.isNotEmpty() && lines[0] == MAGIC) { "not a tape file" }
            val header = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) header[line.substringBefore('=')] = line.substringAfter('=')
            val n = (file.size - i) / 8
            val words = LongArray(n)
            for (w in 0 until n) {
                var v = 0L
                for (b in 0 until 8) v = v or ((file[i + w * 8 + b].toLong() and 0xFF) shl (8 * b))
                words[w] = v
            }
            return TapeData(header, words)
        }
    }
}
