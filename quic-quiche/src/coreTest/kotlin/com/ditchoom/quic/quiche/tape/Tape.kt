@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.tape

import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.quic.quiche.currentThreadId
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt

/**
 * How many bytes the tapes of one test keep together: past this they record nothing more, count what they lose, and a replay follows them
 * to there. A test that makes an api for each of hundreds of seeds shares it among them.
 */
internal const val TAPE_CAP_BYTES: Int = 16 * 1024 * 1024

/** What the tapes of one test may still take of memory: they share it, however many write at once. */
internal class TapeBudget(
    bytes: Int = TAPE_CAP_BYTES,
) {
    private val leftWords = AtomicInt(bytes / 8)

    /** Any thread: takes [want] words, or what is left when that is at least [need]; answers how many, 0 for none. */
    fun take(
        want: Int,
        need: Int,
    ): Int {
        while (true) {
            val left = leftWords.load()
            val given = minOf(want, left)
            if (given < need || given <= 0) return 0
            if (leftWords.compareAndSet(left, left - given)) return given
        }
    }
}

/** What a segment of a record holds. */
internal object SegmentKind {
    /** Bytes quiche wrote into memory the core handed it: a replay writes them there again. */
    const val OUT = 0

    /** The first bytes of what the core handed quiche, kept to read the record (a datagram's header). */
    const val HEAD = 1

    /** An id, token or key the core drew and gave quiche: a replay pairs it with its own draw, by order. */
    const val DRAW = 2
}

/**
 * How many bytes of a datagram a tape keeps: the header with both connection ids of any version-1 packet. A datagram quiche wrote that
 * starts with a long header is kept whole: the packets of a handshake share datagrams, and a test that looks for the second one reads past
 * the first; a connection writes few of them.
 */
internal const val DATAGRAM_HEAD_BYTES = 64

/**
 * Every call a QUIC core made on its three injected interfaces ([com.ditchoom.quic.quiche.QuicheApi],
 * [com.ditchoom.quic.quiche.core.udp.DatagramBatchIo], [com.ditchoom.quic.quiche.core.time.LoopClock]) and the answer each gave, in
 * order, in a growing array of longs. A record is
 *
 * ```
 * word 0   op (12 bits) | argument count (8) | answer count (8) | 1 if the call threw (bit 28)
 * word 1   the calling thread's id, low 32 bits | segment words << 32
 * args     one word each (an id, a length, a flag; an address is kept for reading, never compared)
 * segments each: kind (4 bits) | argument number (8) | byte count << 12, then the bytes in whole words
 * answers  one word each
 * ```
 *
 * A call made from within a call of the same thread (the clock read an io call's fake makes) is not kept, on the tape or in a replay.
 * Writing a record allocates only when the array doubles, takes no lock, makes no system call and hops no thread: one thread is inside
 * a connection at a time, and a call that finds another thread inside marks the tape [overlapped] instead of waiting for it. Once
 * [budget] is spent the tape stops recording and is [cut]; it keeps what it has. Its memory goes back with [release], as its test ends: the
 * api that writes it may be kept for the life of the process.
 */
internal class Tape(
    private val budget: TapeBudget = TapeBudget(),
) : CallSink {
    private var words = LongArray(budget.take(INITIAL_WORDS, 1))
    private var pos = 0
    private var startAt = 0
    private var argc = 0
    private var ansc = 0
    private var segWords = 0
    private var recording = false

    @Volatile private var released = false

    @Volatile private var inside = 0L

    /** How many calls the thread inside made, in turn, from within that call (a clock read inside an io call): they are not kept. */
    private var nested = 0

    /** How many calls were recorded. */
    var calls = 0
        private set

    /** Whether the tape reached its cap: it holds the start of the connection and nothing after. */
    var cut = false
        private set

    /** How many calls came after the tape was cut: what it lost. */
    var lost = 0
        private set

    /** Whether two threads were inside the tape's interfaces at once: its order is not the connection's order. */
    var overlapped = false
        private set

    /** How many words are written. */
    val size: Int get() = pos

    /** Whether its api was called: a tape that kept none of those calls, the cap being spent before it began, is a cut one, and not no tape. */
    val used: Boolean get() = calls + lost > 0

    /** How many bytes the tape holds in memory. */
    val held: Int get() = words.size * 8

    /** The test is over: the tape's memory is given up and it records nothing more, whoever still calls the api it belongs to. */
    fun release() {
        released = true
        words = LongArray(0)
        pos = 0
    }

    /** A copy of the words written, for writing a file or reading the tape in this process. */
    fun snapshot(): LongArray = words.copyOf(minOf(pos, words.size))

    /** Begins the record of call [op]. */
    override fun open(op: Int) {
        if (released) {
            recording = false
            return
        }
        val tid = currentThreadId()
        if (inside != 0L) {
            if (inside == tid) {
                nested++
                return
            }
            overlapped = true
        }
        inside = tid
        if (cut || overlapped) {
            recording = false
            if (cut) lost++
            return
        }
        recording = true
        startAt = pos
        argc = 0
        ansc = 0
        segWords = 0
        guarded {
            room(HEADER_WORDS)
            if (!recording) return
            words[pos] = op.toLong()
            words[pos + 1] = tid and THREAD_MASK
            pos += HEADER_WORDS
        }
    }

    override fun arg(v: Long) {
        if (nested > 0 || !recording) return
        guarded {
            room(1)
            if (!recording) return
            words[pos++] = v
            argc++
        }
    }

    /** Keeps the [len] bytes at [addr] as a segment of [kind] for argument [param], read now, at most [limit] of them. */
    override fun segment(
        kind: Int,
        param: Int,
        addr: Long,
        len: Int,
        limit: Int,
    ) {
        if (nested > 0 || !recording || addr == 0L || len <= 0) return
        val n = if (kind == SegmentKind.OUT && limit == DATAGRAM_HEAD_BYTES && longHeaderAt(addr)) len else minOf(len, limit)
        val w = (n + 7) ushr 3
        guarded {
            room(1 + w)
            if (!recording) return
            words[pos++] = kind.toLong() or (param.toLong() shl 4) or (n.toLong() shl 12)
            var i = 0
            var at = addr
            while (i + 8 <= n) {
                words[pos++] = UnsafeMemory.getLong(at)
                at += 8
                i += 8
            }
            if (i < n) {
                var last = 0L
                var shift = 0
                while (i < n) {
                    last = last or ((UnsafeMemory.getByte(at).toLong() and 0xFF) shl shift)
                    shift += 8
                    at++
                    i++
                }
                words[pos++] = last
            }
            segWords += 1 + w
        }
    }

    private fun longHeaderAt(addr: Long): Boolean = UnsafeMemory.getByte(addr).toInt() and LONG_HEADER != 0

    /** Keeps [n] bytes read from memory as a segment, for a length the call itself wrote at [lengthAddr] as a 64-bit value. */
    fun segmentOfLength(
        kind: Int,
        param: Int,
        addr: Long,
        lengthAddr: Long,
        limit: Int,
    ) {
        if (nested > 0 || !recording || lengthAddr == 0L) return
        val n = UnsafeMemory.getLong(lengthAddr)
        if (n in 1..limit) segment(kind, param, addr, n.toInt(), limit)
    }

    /** [segmentOfLength] for a length the call wrote at [lengthAddr] as a 32-bit value. */
    fun segmentOfInt(
        kind: Int,
        param: Int,
        addr: Long,
        lengthAddr: Long,
        limit: Int,
    ) {
        if (nested > 0 || !recording || lengthAddr == 0L) return
        val n = UnsafeMemory.getInt(lengthAddr)
        if (n in 1..limit) segment(kind, param, addr, n, limit)
    }

    override fun answer(v: Long) {
        if (nested > 0 || !recording) return
        guarded {
            room(1)
            if (!recording) return
            words[pos++] = v
            ansc++
        }
    }

    fun answer(v: Int) = answer(v.toLong())

    fun answer(v: Boolean) = answer(if (v) 1L else 0L)

    /** Ends the record: the call returned, or threw when [threw]. */
    override fun close(threw: Boolean) {
        if (nested > 0) {
            nested--
            return
        }
        inside = 0L
        if (!recording) return
        recording = false
        guarded {
            words[startAt] =
                words[startAt] or (argc.toLong() shl 12) or (ansc.toLong() shl 20) or (if (threw) 1L shl 28 else 0L)
            words[startAt + 1] = words[startAt + 1] or (segWords.toLong() shl 32)
            calls++
        }
    }

    /**
     * Runs a write of the tape. Two threads inside at once can leave the array and its position out of step: a write that then fails
     * must never reach the core that was being recorded, so the tape marks itself overlapped (it is refused when replayed) and stops.
     */
    private inline fun guarded(write: () -> Unit) {
        try {
            write()
        } catch (e: RuntimeException) {
            overlapped = true
            recording = false
        } catch (e: Error) {
            // No memory for the next piece: the tape ends here, and the core that is recorded goes on.
            cut = true
            lost++
            recording = false
        }
    }

    private fun room(n: Int) {
        val need = pos + n - words.size
        if (need <= 0) return
        val more = budget.take(maxOf(words.size, need), need)
        if (more == 0) {
            // The record in progress is dropped whole: a tape never holds half a call.
            pos = startAt
            cut = true
            lost++
            recording = false
            return
        }
        words = words.copyOf(words.size + more)
    }

    companion object {
        const val HEADER_WORDS = 2
        const val THREAD_MASK = 0xFFFF_FFFFL
        private const val INITIAL_WORDS = 4096
        private const val LONG_HEADER = 0x80
    }
}
