package com.ditchoom.quic.quiche.tape

/**
 * A tape as text, one line per call: its number, the thread (t1, t2 in order of first appearance), the call with its arguments
 * named, and the answer in words (what quiche took, what it read, why it refused), then the bytes quiche wrote into the core's
 * memory. The dump of a tape made on one machine reads the same on any other.
 */
internal object TapeDump {
    fun render(data: TapeData): String =
        buildString {
            append("tape of the core's calls on QuicheApi, EndpointLinks and LoopClock (one line per call)\n")
            for ((k, v) in data.header) {
                append("# ")
                    .append(k)
                    .append(": ")
                    .append(v)
                    .append('\n')
            }
            val threads = ArrayList<Long>()
            val records = data.records()
            append("# calls: ").append(records.size).append('\n')
            for ((i, r) in records.withIndex()) {
                if (r.thread !in threads) threads += r.thread
                append('#')
                    .append(i + 1)
                    .append(" t")
                    .append(threads.indexOf(r.thread) + 1)
                    .append(' ')
                append(line(r))
                append('\n')
            }
        }

    private fun nameOf(op: Int): String = if (op < TapeOp.COUNT) TapeOp.NAMES[op] else TapeIoOp.NAMES[op] ?: "op$op"

    private fun slotNames(op: Int): List<String> =
        (if (op < TapeOp.COUNT) TapeOp.SLOTS[op] else TapeIoOp.SLOTS[op].orEmpty())
            .split(',')
            .filter { it.isNotEmpty() }
            .map { it.substringBefore(':') }

    private fun answerType(op: Int): String = if (op < TapeOp.COUNT) TapeOp.ANSWERS[op] else TapeIoOp.ANSWERS[op].orEmpty()

    private fun line(r: TapeRecord): String {
        val names = slotNames(r.op)
        val shown = (0 until r.argCount).filter { isShown(names.getOrNull(it)) }
        val args = shown.joinToString(", ") { "${names.getOrElse(it) { "arg$it" }}=${r.arg(it)}" }
        val answer = if (r.threw) "THREW" else describeAnswer(answerType(r.op), (0 until r.answerCount).map { r.answer(it) })
        val segments =
            r.segments().joinToString("") { seg ->
                val kind =
                    when (seg.kind) {
                        SegmentKind.OUT -> "quiche wrote"
                        SegmentKind.HEAD -> "head of"
                        else -> "core drew"
                    }
                "\n      $kind ${seg.bytes.size} bytes at ${names.getOrElse(seg.param) { "arg${seg.param}" }}: ${hex(seg.bytes)}"
            }
        return "${nameOf(r.op)}($args) -> $answer$segments"
    }

    // Addresses and handles say nothing in a dump; a name that is neither is shown.
    private fun isShown(name: String?): Boolean =
        name == null ||
            !(name.endsWith("Addr") || name.endsWith("Out") || name == "buf" || name == "out" || name.startsWith("seqOut"))

    private fun hex(bytes: ByteArray): String {
        val shown = bytes.take(24).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return if (bytes.size > 24) "$shown..." else shown
    }

    fun describeAnswer(
        type: String,
        w: List<Long>,
    ): String {
        fun at(i: Int) = w.getOrElse(i) { 0L }
        return when (type) {
            "Unit" -> "done"
            "Int", "Long" -> at(0).toString()
            "Boolean" -> if (at(0) != 0L) "true" else "false"
            "QuicheConfig", "QuicheConn", "QuicheRecvInfo", "QuicheSendInfo", "QuicheStreamIter" -> "handle ${at(0)}"
            "QuicheAccept" -> if (at(0) == 0L) "refused" else "made connection ${at(0)}"
            "StreamRecvResult" ->
                when (at(0)) {
                    0L -> "read ${at(1)} bytes" + if (at(2) != 0L) ", and the FIN" else ""
                    1L -> "nothing to read yet"
                    2L -> "error ${at(1)}"
                    3L -> "the peer reset the stream, code ${at(1)}"
                    else -> "the connection is gone"
                }
            "StreamSendResult" ->
                when {
                    at(0) >= 0 -> "quiche took ${at(0)} bytes"
                    at(0) == -1L -> "quiche took nothing (it is full)"
                    at(0) == -15L -> "the peer stopped reading, code ${at(1)}"
                    at(0) == -16L -> "the stream was reset, code ${at(1)}"
                    else -> "error ${at(0)}"
                }
            "StreamRecvStep" -> {
                val p = at(0)
                when (p ushr 62) {
                    0L -> "read ${p and 0xFFFFFFFFL} bytes" + if (p and (1L shl 32) != 0L) ", and the FIN" else ""
                    1L -> "the connection is gone"
                    2L -> "the peer reset the stream, code ${p and ((1L shl 62) - 1)}"
                    else -> if (p.toInt() == -1) "nothing to read yet" else "error ${p.toInt()}"
                }
            }
            "StreamSendStep" -> {
                val p = at(0)
                when (p ushr 62) {
                    0L -> "quiche took ${p.toInt()} bytes"
                    1L -> "the peer stopped reading, code ${p and ((1L shl 62) - 1)}"
                    2L -> "the stream was reset, code ${p and ((1L shl 62) - 1)}"
                    else -> if (p.toInt() == -1) "quiche took nothing (it is full)" else "error ${p.toInt()}"
                }
            }
            "NextStream" -> if (at(0) < 0) "no more streams" else "stream ${at(0)}"
            "QuicStreamId?" -> if (at(0) < 0) "none" else "stream ${at(0)}"
            "Duration?" -> if (at(0) == Long.MIN_VALUE) "no timeout" else "${at(0)} ns"
            "OwnIdFacts" -> "bits ${at(0)}"
            "PathIdLimit", "PathOpening", "QuicheNumber" -> "${at(0)}"
            "QuichePathEventType?" -> if (at(0) == 0L) "no event" else "event ${at(0) - 1}"
            "QuicError?" -> if (at(0) == 0L) "none" else (if (at(1) != 0L) "application error " else "transport error ") + at(2)
            "QuichePeerClose" -> if (at(0) == 0L) "the peer has not closed" else "the peer closed, code ${at(1)}"
            "ProbeOutcome", "MigrateOutcome" -> if (at(0) == 0L) "accepted, id sequence ${at(1)}" else "rejected, code ${at(1)}"
            "QuicConnStats?", "QuicPathStats?", "PeerTransportParams" -> "${w.size - 1} fields"
            "BatchSent" -> if (at(0) == 0L) "every datagram taken" else "${at(0) - 1} taken, the rest refused"
            "ReceiveResult+count" -> {
                val kind =
                    listOf(
                        "got",
                        "got, more waiting",
                        "got, socket empty",
                        "nothing",
                        "failed",
                    ).getOrElse(at(0).toInt()) { "kind ${at(0)}" }
                "$kind, ${at(1)} datagrams"
            }
            "SocketProbe" -> if (at(0) == 0L) "open" else "closed"
            "Beside" ->
                listOf(
                    "",
                    "opened",
                    "refused",
                    "arriving",
                    "unsupported",
                    "unpinnable",
                ).getOrElse(at(0).toInt()) { "kind ${at(0)}" }
            "Nanos" -> "${at(0)} ns"
            else -> w.joinToString(" ")
        }
    }
}
