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

/** A tape as read from a file or taken from a recording: its header lines and its words. */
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

    /** The order of the calls as one number: which calls were made, one after the other, whatever they carried. Equal for two runs that did the same. */
    fun order(): Long = records().fold(0L) { sum, record -> sum * ORDER_FACTOR + record.op + 1 }

    /** Why this tape cannot be replayed, or an empty string when it can. */
    fun refusal(): String =
        when {
            header["cut"] == "true" ->
                "the tape was cut at ${header["capBytes"]} bytes: it holds the start of the connections and nothing after, " +
                    "so a replay would run out of tape"
            header["overlapped"] == "true" ->
                "two threads were inside the tape's interfaces at once: the order of its calls is not one connection's order"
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
