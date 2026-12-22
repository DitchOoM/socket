@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Pool
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.loop.LoopIdle
import com.ditchoom.quic.quiche.isProcessNetworkFactory
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What an idle read slot holds: nothing, a read's unused buffer with its answer ([ReadAnswer.Data]), or, for one connection's own slot, that the connection ended. */
internal sealed interface Idle {
    data object Empty : Idle

    data object Closed : Idle
}

/** Whose idle read buffers a connection uses: the process's bank, or one buffer of its own. */
internal sealed interface IdleHome {
    /** The connection's factory is the process's network factory: buffers pass between connections through the bank. */
    data object Process : IdleHome

    /** The connection's factory is its own: it keeps one idle read buffer for its life, never handed to another factory's connection. */
    data object Own : IdleHome
}

/**
 * The read buffers the process keeps for the next stream's first read, not one per connection: a connection that finished
 * its streams holds none, so a server's or a phone's idle connections cost nothing for reads. A read that ended without
 * handing its buffer to its caller (the stream finished or was reset) leaves it here ([IdleRead.keep]); the next stream to
 * start, on any connection, takes it ([IdleRead.take]) and so allocates nothing, where handing it back to a pooled factory
 * would allocate a node. At most [SLOTS] are kept: a buffer left when all are taken is freed. What rests here is at most what
 * the process once had reading at the same moment (a buffer is parked only after a read held it), and never more than [SLOTS]
 * times the idle read size.
 *
 * Why 256 and not 4: with 64 or 256 connections each opening a stream a request, four slots missed on 1.3 to 1.7 reads in
 * every request, each a 64 KiB direct allocation and free (2.2 GB/s of them at 25,000 requests a second); sixteen on 0.7 to 1.4,
 * sixty-four on 0.03 (64 connections) and 0.65 (256), and 256 on under 0.01 (docs/perf-log.md, 2026-12-12).
 */
@Pool
internal class IdleReadBank(
    slotBits: Int = SLOT_BITS,
    private val cells: IdleCells = AtomicIdleCells(slotsOf(slotBits)),
    timer: BankTimer = BankTimer.Off,
) : LoopIdle {
    /** The loop's timer, handed once by the loop at construction ([armedBy]); [BankTimer.Off] until then. */
    private val timerCell = AtomicReference<BankTimer>(timer)

    override fun armedBy(arm: (Long) -> Unit) = timerCell.store(BankTimer.On(arm))

    /** The slot count is a power of two by construction: two to the [slotBits], within the bits an index has. */
    private val slotCount = slotsOf(slotBits)

    /** Where [park] starts, so parks spread over the slots instead of meeting at one. */
    private val turn = AtomicInt(0)

    /** The slot of the latest park: [claim] starts there, so one buffer going round costs one look, not a scan of every slot. */
    private val latest = AtomicInt(0)

    /** The first kept answer this thread takes out of a slot, scanning on from the latest park; [Idle.Empty] when none holds [capacity]. */
    fun claim(capacity: Int): Idle {
        if (slotCount == 0) return Idle.Empty
        val first = latest.load()
        for (i in 0 until slotCount) {
            val at = (first + i) and (slotCount - 1)
            val kept = cells.load(at)
            if (kept is ReadAnswer.Data && cells.compareAndSet(at, kept, Idle.Empty)) {
                if (kept.buffer.capacity >= capacity) return kept
                kept.buffer.freeNativeMemory()
            }
        }
        return Idle.Empty
    }

    /**
     * Parks [unused] in a free slot; false when every slot is taken. Inside the bank's loop, which is also where the sweep runs: the
     * first park after a sweep arms the next one ([BankTimer]).
     */
    fun park(unused: ReadAnswer.Data): Boolean {
        if (slotCount == 0) return false
        val first = turn.fetchAndAdd(1)
        for (i in 0 until slotCount) {
            val at = (first + i) and (slotCount - 1)
            if (cells.compareAndSet(at, Idle.Empty, unused)) {
                latest.store(at)
                armSweep()
                return true
            }
        }
        return false
    }

    /** The loop's thread only. */
    private var sweeping = Sweep.Rest

    /** What each slot held at the previous sweep; made by the first park of a bank that has a timer. The loop's thread only. */
    private var seen: Array<Idle> = NOTHING_SEEN

    private fun armSweep() {
        val on = timerCell.load()
        if (sweeping == Sweep.Armed || on !is BankTimer.On) return
        if (seen === NOTHING_SEEN) seen = Array(slotCount) { Idle.Empty }
        sweeping = Sweep.Armed
        on.armAfter(IDLE_PERIOD_NANOS)
    }

    /**
     * The timer fired, on the loop: a buffer that sat in the same slot for a whole period is freed, the others are marked for the next
     * one (the rule of the TCP pool's idle trim, [IDLE_PERIOD_NANOS], applied in two steps so a buffer used just before a sweep is not
     * freed by it). A bank still holding buffers arms the next sweep; an empty one rests until the next park.
     */
    override fun sweep() {
        sweeping = Sweep.Rest
        var holding = false
        for (at in 0 until slotCount) {
            val kept = cells.load(at)
            if (kept !is ReadAnswer.Data) {
                seen[at] = Idle.Empty
            } else if (seen[at] === kept && cells.compareAndSet(at, kept, Idle.Empty)) {
                // The same buffer as a whole period ago: a claimer that took it meanwhile made the swap fail, and nothing is freed twice.
                seen[at] = Idle.Empty
                kept.buffer.freeNativeMemory()
            } else {
                seen[at] = kept
                holding = true
            }
        }
        if (holding) armSweep()
    }

    /** The loop is closing: every buffer kept is freed, no further sweep is armed, and the slots go back to the process's budget. */
    override fun close() {
        drain()
        sweeping = Sweep.Armed
        Budget.giveBack(slotCount)
    }

    /** How many buffers the bank keeps now: at most the slot count. Read by a test that accounts for them by name. */
    fun held(): Int {
        var n = 0
        for (at in 0 until slotCount) if (cells.load(at) is ReadAnswer.Data) n++
        return n
    }

    /** How many buffers rest in the bank now: a count for a test or a report, which a claim or a park moving at the same moment may change. */
    override fun resting(): Int {
        var n = 0
        for (at in 0 until slotCount) if (cells.load(at) is ReadAnswer.Data) n++
        return n
    }

    /** Frees every buffer kept, for a process or test that wants its direct memory back; later reads allocate again. */
    fun drain() {
        for (at in 0 until slotCount) {
            val kept = cells.exchange(at, Idle.Empty)
            if (kept is ReadAnswer.Data) kept.buffer.freeNativeMemory()
        }
    }

    companion object {
        /**
         * How long a buffer may rest before the bank frees it: the TCP pool's `IDLE_BEFORE_TRIM_NANOS` (five seconds, the lane's idle
         * trim), the same period and the same two-step rule, so a phone's idle connection gives both back together.
         */
        const val IDLE_PERIOD_NANOS = 5_000_000_000L

        private val NOTHING_SEEN = emptyArray<Idle>()

        /** The bank keeps 2 to the [SLOT_BITS] buffers. */
        const val SLOT_BITS = 8
        const val SLOTS = 1 shl SLOT_BITS
        private const val MAX_SLOT_BITS = 30

        private fun slotsOf(slotBits: Int) = if (slotBits < 0) 0 else 1 shl slotBits.coerceAtMost(MAX_SLOT_BITS)

        /** The bank of a connection no loop owns (a test's): it keeps buffers, and nothing sweeps it. */
        val process = IdleReadBank()

        /**
         * SCRATCH, for the sizing measurement of alpha12 (`:benchmark-jvm:quicBankCompare` sets it by reflection (askForSlotBits) from `SCRATCH_BANK_BITS`);
         * removed or replaced by the measured constant before anything ships: the base-2 logarithm of the slots a loop's bank is asked for.
         */
        @kotlin.concurrent.Volatile
        var scratchBankBits: Int = PER_LOOP_BITS
            private set

        /** SCRATCH, with [scratchBankBits]: the sizing run asks every loop's bank for 2 to the [bits] slots from here on. */
        fun askForSlotBits(bits: Int) {
            scratchBankBits = bits
        }

        /** The most slots one loop's bank has: 2 to the [PER_LOOP_BITS]. */
        const val PER_LOOP_BITS = 5

        /**
         * A loop's own bank: [PER_LOOP_BITS] slots at most, fewer once the loops already made hold [SLOTS] between them, none past
         * that, so the process never keeps more than [SLOTS] buffers (16 MiB) however many loops it runs. The loop that is given it sweeps it.
         */
        fun forLoop(): IdleReadBank {
            val granted = Budget.take(1 shl scratchBankBits)
            return IdleReadBank(if (granted == 0) -1 else 31 - granted.countLeadingZeroBits())
        }
    }

    /** The slots the loops' banks hold between them, at most [SLOTS]. */
    @Published
    private object Budget {
        private val used = AtomicInt(0)

        /** Up to [wanted] slots, the largest power of two within what is left; 0 when none is. */
        fun take(wanted: Int): Int {
            while (true) {
                val now = used.load()
                val left = SLOTS - now
                if (left <= 0) return 0
                val grant = minOf(wanted, left).takeHighestOneBit()
                if (used.compareAndSet(now, now + grant)) return grant
            }
        }

        fun giveBack(slots: Int) {
            used.fetchAndAdd(-slots)
        }
    }
}

/** The loop's timer for a bank. A bank without one ([Off]: a test of the claim and park alone) is never swept. */
internal sealed interface BankTimer {
    data object Off : BankTimer

    /** Asks that [IdleReadBank.sweep] runs on the loop [period] from now. */
    class On(
        private val arming: (Long) -> Unit,
    ) : BankTimer {
        fun armAfter(period: Long) = arming(period)
    }
}

/** Whether the bank's next sweep is asked for. */
private enum class Sweep { Rest, Armed }

/** The bank's slots: each holds [Idle.Empty] or a kept answer. A seam so a test can pause a thread between a load and its swap. */
internal interface IdleCells {
    fun load(at: Int): Idle

    fun compareAndSet(
        at: Int,
        expected: Idle,
        new: Idle,
    ): Boolean

    fun exchange(
        at: Int,
        new: Idle,
    ): Idle
}

@Pool
internal class AtomicIdleCells(
    size: Int,
) : IdleCells {
    private val slots = AtomicArray(Array<Idle>(size) { Idle.Empty })

    override fun load(at: Int): Idle = slots.loadAt(at)

    override fun compareAndSet(
        at: Int,
        expected: Idle,
        new: Idle,
    ) = slots.compareAndSetAt(at, expected, new)

    override fun exchange(
        at: Int,
        new: Idle,
    ): Idle = slots.exchangeAt(at, new)
}

/**
 * A connection's way to the process's idle read buffers ([IdleReadBank]) for buffers of the process's network factory, which
 * is every connection's default. A connection of a factory of its own (a test's, a counting one) keeps one idle read
 * buffer of its own for its life instead, so a buffer is never handed to a connection of another factory. A caller makes
 * its read's buffer on its own thread before handing the read over ([take]), so whoever runs the read, the loop included,
 * allocates nothing for it.
 */
@Published
internal class IdleRead(
    private val bank: IdleReadBank = IdleReadBank.process,
) {
    private val own = AtomicReference<Idle>(Idle.Empty)

    /** Any thread: a kept answer when one holds [capacity] bytes, else a new one from [factory]; limited to [capacity]. */
    fun take(
        capacity: Int,
        factory: BufferFactory,
    ): ReadAnswer.Data {
        val claimed =
            when (homeOf(factory)) {
                is IdleHome.Process -> bank.claim(capacity)
                is IdleHome.Own -> claimOwn(capacity)
            }
        val into =
            when (claimed) {
                is ReadAnswer.Data -> claimed
                is Idle.Empty, is Idle.Closed -> ReadAnswer.Data(factory.allocate(capacity.bytes))
            }
        // A pooled factory may return a larger buffer than asked for; the read asks for the chunk, not the buffer.
        into.buffer.position(0)
        into.buffer.setLimit(capacity)
        return into
    }

    /**
     * Inside the connection: keeps [unused], made by a factory of [home], for a next read; when the connection ended or there is
     * no room to keep it, frees it.
     */
    fun keep(
        unused: ReadAnswer.Data,
        home: IdleHome,
    ) {
        var held = unused
        val kept =
            when (home) {
                is IdleHome.Process ->
                    own.load() !is Idle.Closed &&
                        run {
                            // A buffer an observing connection's seat counted moves to the bank uncounted: the seat tells it given back now.
                            held = unseated(unused)
                            bank.park(held)
                        }
                is IdleHome.Own -> own.compareAndSet(Idle.Empty, unused)
            }
        if (!kept) held.buffer.freeNativeMemory()
    }

    private fun unseated(answer: ReadAnswer.Data): ReadAnswer.Data {
        val memory = BufferSeat.unseated(answer.buffer)
        return if (memory === answer.buffer) answer else ReadAnswer.Data(memory)
    }

    /** Inside, once the connection ended: frees what it keeps of its own, and every later [keep] frees its buffer. */
    fun close() {
        when (val kept = own.exchange(Idle.Closed)) {
            is ReadAnswer.Data -> kept.buffer.freeNativeMemory()
            is Idle.Empty, is Idle.Closed -> Unit
        }
    }

    private fun claimOwn(capacity: Int): Idle {
        val kept = own.load()
        if (kept !is ReadAnswer.Data || !own.compareAndSet(kept, Idle.Empty)) return Idle.Empty
        if (kept.buffer.capacity >= capacity) return kept
        kept.buffer.freeNativeMemory()
        return Idle.Empty
    }

    /** Only buffers of the process's network factory are kept for other connections. */
    fun homeOf(factory: BufferFactory): IdleHome = if (isProcessNetworkFactory(factory)) IdleHome.Process else IdleHome.Own
}
