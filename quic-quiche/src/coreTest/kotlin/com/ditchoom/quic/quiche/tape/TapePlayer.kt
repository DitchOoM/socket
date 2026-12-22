package com.ditchoom.quic.quiche.tape

import com.ditchoom.buffer.UnsafeMemory
import kotlin.concurrent.Volatile

/** Where a replay stopped following its tape: the number of the call (from 1), and why, in words. */
internal sealed class Divergence(
    val call: Int,
    val text: String,
) {
    /** The core asked for something the tape does not hold there. */
    class Different(
        call: Int,
        text: String,
    ) : Divergence(call, text)

    /** The tape was cut at its cap and the core followed it to there: what came after was not kept. */
    class Cut(
        call: Int,
        text: String,
    ) : Divergence(call, text)
}

/** Thrown into the core at the first difference, so that nothing after it runs on made-up answers. */
internal class TapeDiverged(
    val divergence: Divergence,
) : Error("DIFFERENT at call ${divergence.call}: ${divergence.text}")

/**
 * Answers a core's calls from a [TapeData], in order, on the one thread the test runs on. A call that is not the next one on the tape,
 * or whose arguments differ from the tape's, is the first [divergence]: it is kept, and thrown as [TapeDiverged], and every call after
 * it throws too. What the core drew (ids, tokens, keys) is swapped for what the tape drew by order ([IdSwap]), because the core's own
 * entropy cannot be seeded.
 */
internal class TapePlayer(
    val data: TapeData,
) {
    private val records = data.records()
    private val swap = IdSwap()

    /** How many calls were asked for so far, the one in progress included. */
    var asked = 0
        private set

    /** The first difference, if the core asked for something else than the tape holds. */
    @Volatile
    var divergence: Divergence? = null
        private set

    /** Whether every call on the tape was asked for. */
    val finished: Boolean get() = asked == records.size

    /** The api that answers from this tape. */
    val api = PlayingQuicheApi(this)

    /** The calls of the io and the clock are checked against the tape, not answered from it: the test owns them. */
    val checker: CallSink = Checker()

    /** The tape's next call, which must be [op]. */
    fun next(op: Int): TapeCall {
        divergence?.let { throw TapeDiverged(it) }
        if (asked >= records.size && data.cut) {
            stop(
                Divergence.Cut(
                    asked,
                    "the tape was cut after $asked calls at ${data.header["capBytes"]} bytes; ${data.header["lost"]} later calls were not kept",
                ),
            )
        }
        if (asked >= records.size) {
            diverge("the core asked for ${nameOf(op)} and the tape has no more calls: it held $asked")
        }
        val record = records[asked]
        asked++
        if (record.op != op) {
            diverge("the core asked for ${nameOf(op)}, the tape holds ${nameOf(record.op)} here", asked)
        }
        return TapeCall(this, record, asked)
    }

    /** What the tape holds after the last call asked for: how the replay ended before the tape did, or an empty string. */
    fun unplayed(): String =
        if (finished) {
            ""
        } else {
            "the core made $asked calls and stopped; the tape holds ${nameOf(
                records[asked].op,
            )} next (call ${asked + 1} of ${records.size})"
        }

    internal fun diverge(
        text: String,
        call: Int = asked,
    ): Nothing = stop(Divergence.Different(call, text))

    private fun stop(here: Divergence): Nothing {
        val first = divergence ?: here.also { divergence = it }
        throw TapeDiverged(first)
    }

    internal fun pair(
        recorded: ByteArray,
        replayed: ByteArray,
    ) = swap.pair(recorded, replayed)

    internal fun swapped(bytes: ByteArray): ByteArray = swap.apply(bytes)

    internal fun describe(record: TapeRecord): String {
        val slots = slotsOf(record.op)
        val args = (0 until record.argCount).joinToString(", ") { "${slots.getOrElse(it) { "arg$it" }}=${record.arg(it)}" }
        return "${nameOf(record.op)}($args)"
    }

    internal fun slotsOf(op: Int): List<String> =
        (if (op < TapeOp.COUNT) TapeOp.SLOTS[op] else TapeIoOp.SLOTS[op].orEmpty())
            .split(',')
            .filter { it.isNotEmpty() }
            .map { it.substringBefore(':') }

    internal fun comparedSlot(
        op: Int,
        slot: Int,
    ): Boolean {
        val text = if (op < TapeOp.COUNT) TapeOp.SLOTS[op] else TapeIoOp.SLOTS[op].orEmpty()
        val s = text.split(',').filter { it.isNotEmpty() }
        return slot >= s.size || s[slot].endsWith(":1")
    }

    private fun nameOf(op: Int): String = if (op < TapeOp.COUNT) TapeOp.NAMES[op] else TapeIoOp.NAMES[op] ?: "op$op"

    /** The io's and the clock's calls: they must be the tape's next call, with the same arguments and the same answers. */
    private inner class Checker : CallSink {
        private var call: TapeCall? = null
        private var answers = 0

        /** Calls made from within the call in progress (a clock read inside an io call): not on the tape, so not checked. */
        private var nested = 0

        override fun open(op: Int) {
            if (call != null) {
                nested++
                return
            }
            call = next(op)
            answers = 0
        }

        override fun arg(v: Long) {
            if (nested > 0) return
            call!!.arg(v)
        }

        override fun segment(
            kind: Int,
            param: Int,
            addr: Long,
            len: Int,
            limit: Int,
        ) = Unit

        override fun answer(v: Long) {
            if (nested > 0) return
            val c = call!!
            if (answers < c.record.answerCount && c.record.answer(answers) != v) {
                diverge("${describe(c.record)} answered $v, the tape holds ${c.record.answer(answers)} (answer ${answers + 1})", c.no)
            }
            answers++
        }

        override fun close(threw: Boolean) {
            if (nested > 0) {
                nested--
                return
            }
            call?.done()
            call = null
        }
    }
}

/** One call of the core being answered: the tape's record for it, and what has been checked of it. */
internal class TapeCall(
    private val player: TapePlayer,
    val record: TapeRecord,
    val no: Int,
) {
    private var slot = 0
    private var draws = 0
    private val recorded = record.segments()

    /** The recorded answer, to read in the order it was written. */
    val answers = Cursor(record)

    /** The core's next argument, as a number: it must be the tape's, unless it is an address. */
    fun arg(v: Long) {
        val expected = if (slot < record.argCount) record.arg(slot) else null
        if (expected == null) {
            player.diverge(
                "${player.describe(record)}: the core passed more arguments (${slot + 1}) than the tape holds (${record.argCount})",
                no,
            )
        }
        if (player.comparedSlot(record.op, slot) && expected != v) {
            val name = player.slotsOf(record.op).getOrElse(slot) { "argument ${slot + 1}" }
            player.diverge("${player.describe(record)}: the core passed $name = $v, the tape holds $expected", no)
        }
        slot++
    }

    /** What the core gave quiche, at [addr]: a draw is paired with the tape's draw of the same order. */
    fun segment(
        kind: Int,
        param: Int,
        addr: Long,
        len: Int,
        limit: Int = Int.MAX_VALUE,
    ) {
        if (kind != SegmentKind.DRAW || addr == 0L) return
        val n = minOf(len, limit)
        val mine = ByteArray(n) { UnsafeMemory.getByte(addr + it) }
        val theirs = recorded.filter { it.kind == SegmentKind.DRAW }.getOrNull(draws++) ?: return
        player.pair(theirs.bytes, mine)
    }

    /**
     * Writes into the core's memory what quiche wrote there when the tape was made: each OUT segment at the address of its argument in
     * [addresses] (the call's arguments as numbers), with the core's own ids in place of the recorded ones; and when [padParam] names an
     * address, zeros after the kept bytes up to [padTo] (a datagram is kept by its head).
     */
    fun out(
        addresses: LongArray,
        padParam: Int = -1,
        padTo: Int = 0,
    ) {
        for (s in recorded) {
            if (s.kind != SegmentKind.OUT) continue
            val at = addresses[s.param]
            if (at == 0L) continue
            val bytes = player.swapped(s.bytes)
            for (i in bytes.indices) UnsafeMemory.putByte(at + i, bytes[i])
            if (s.param == padParam) for (i in bytes.size until padTo) UnsafeMemory.putByte(at + i, 0)
        }
    }

    /** The core made every argument the tape holds. */
    fun done() {
        if (slot != record.argCount) {
            player.diverge("${player.describe(record)}: the core passed $slot arguments, the tape holds ${record.argCount}", no)
        }
        if (record.threw) throw TapeThrew(player.describe(record))
    }
}

/** The recorded call threw when the tape was made; what it threw is not kept. */
internal class TapeThrew(
    val call: String,
) : Error("the recorded call threw: $call")

/**
 * What the core drew and gave quiche (an id, a token, a key) is a different number each run, and the bytes quiche gives back and the
 * datagrams it writes carry the tape's. This pairs the tape's k-th draw with the replay's k-th and rewrites the tape's bytes as the
 * replay's wherever they appear.
 */
internal class IdSwap {
    private val recorded = ArrayList<ByteArray>()
    private val replayed = ArrayList<ByteArray>()

    fun pair(
        was: ByteArray,
        now: ByteArray,
    ) {
        if (was.size != now.size || was.contentEquals(now)) return
        recorded += was
        replayed += now
    }

    fun apply(bytes: ByteArray): ByteArray {
        if (recorded.isEmpty()) return bytes
        var out: ByteArray? = null
        for (k in recorded.indices) {
            val was = recorded[k]
            val now = replayed[k]
            var i = 0
            while (i + was.size <= bytes.size) {
                var same = true
                for (j in was.indices) {
                    if (bytes[i + j] != was[j]) {
                        same = false
                        break
                    }
                }
                if (same) {
                    val target = out ?: bytes.copyOf().also { out = it }
                    now.copyInto(target, i)
                    i += was.size
                } else {
                    i++
                }
            }
        }
        return out ?: bytes
    }
}
