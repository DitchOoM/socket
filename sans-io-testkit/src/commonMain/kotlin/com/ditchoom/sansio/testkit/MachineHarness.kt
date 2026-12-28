@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.CreditedRun
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkMoves
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.conformance.ExaminedBuffer
import com.ditchoom.sansio.testkit.conformance.Metering
import com.ditchoom.sansio.testkit.conformance.WorkMeter

/**
 * Drives one [Machine] as its link would, with no network and no session: the scripted link of the test kit. The test
 * delivers bytes split at any offset ([feed]), grants room in any amount ([room]), moves time ([advance]) and ends the
 * link in any way ([end], [finish]). The harness is the layer below: it holds what the machine leaves unread and offers
 * it again with the next bytes, as rule 1 says, and checks every rule it can see on each call, throwing
 * [ContractViolation] at the call that broke it.
 *
 * What it does as a host:
 * - The first action opens the stream: one [Machine.onFlush] before anything else.
 * - A [feed] is one turn: the bytes are appended, offered as the last [Want] allows, then [Machine.onFlush] runs.
 *   `Want.More` waits for new bytes; `Want.atLeast(n)` for `n` unread; `Want.Hold` for the next `onFlush`;
 *   `Want.stop(code)` ends input (later bytes are discarded and counted). A mark is offered once, at its position.
 * - `Want.Hold`: after the flush that follows it the held bytes are offered again. A hold that this flush could not relieve (nothing was
 *   read, nothing was written, and the outlet is closed, [room] is zero or output is not yet taken) is not offered again in a loop, as the
 *   real lane does not: it waits for the next event ([feed], [room], [flush], a due [advance]) or the machine's own deadline, and reading
 *   stays held. With room available and no progress it is still [ContractRule.Spin].
 * - `Next.Reoffer`: what is unread is offered again at once, as though it had just arrived, and `onFlush` runs again
 *   whether or not anything was offered. Answering `Next.Reoffer` to that flush when the re-offer read no byte and was
 *   handed no mark is [ContractRule.Spin].
 * - `Next.abort(code)` ends the link: [Machine.onEnd] gets `End.WeReset(code)`. The peer's `Finished` delivered and
 *   the machine's own `Mark.Finished` cut ends it as `End.PeerFinished`. [end] ends it any other way. `onEnd` runs once.
 * - `Next.wakeAt(t)`: [advance] runs `onFlush` once the clock reaches `t`.
 *
 * Steady state allocates nothing: input and output live in buffers made here, kept slices come from a pool, and the
 * answers are values. Confined to the test's thread.
 */
public class MachineHarness(
    private val machine: Machine,
    /** The clock every call's `now` is read from. */
    public val clock: VirtualClock,
    /** The most the layer below holds for the machine: bytes unread plus bytes kept and not released. */
    public val holdBound: Int,
    /** The output kept between takes. */
    outputCapacity: Int,
) {
    /** A harness with a fresh [VirtualClock], a 64 KiB hold bound and 64 KiB of output between takes. */
    public constructor(machine: Machine) : this(machine, VirtualClock(), DEFAULT_BOUND, DEFAULT_BOUND)

    // ── input: [head, tail) unread in `inBuf`; kept slices live below `head` ─────────────────────────────────────────
    private val inBuf: PlatformBuffer = BufferFactory.managed().allocate(holdBound.bytes)
    private val inView: PlatformBuffer = wholeView(inBuf)
    private val inSeen = ExaminedBuffer(inView)

    /** Which [Machine.onBytes] call is running, or ran last: a slice of the lent bytes is good only for the one that took it. */
    internal var callNumber = 0
    private val lentView = LentInBytes(this, inView)
    private val lentSeen = LentInBytes(this, inSeen)

    /** What an offer is charged to the run's work meter: every byte shown, or the bytes the machine looked at. Set before the first call. */
    public var metering: Metering = Metering.Shown

    /** Whether a slice of the lent bytes is checked to be used only in the call that took it. Off only to measure what a machine allocates by itself: the check is an object for each slice (24 B on the JVM). */
    public var lending: Lending = Lending.Checked
    private var head = 0
    private var tail = 0
    private var freshBytes = 0
    private var want: Want = Want.More
    private var holding = HoldState.Offering

    // Bytes read or kept plus marks handed over, ever: what a re-offer must move to be progress.
    private var progress = 0L

    // [progress] when the last flush answered `Next.Reoffer`, until the flush after it; else NO_REOFFER.
    private var reofferedAt = NO_REOFFER

    // Marks queued at input positions; each is offered once, at its position.
    private val markAt = IntArray(MARKS)
    private val markOf = IntArray(MARKS)
    private var marksFirst = 0
    private var marksCount = 0
    private var peerFinished = Phase.Open

    // ── kept slices ───────────────────────────────────────────────────────────────────────────────────────────────
    private var pool = arrayOf(PooledKept(this, wholeView(inBuf)))
    private var poolFree = 1
    private var keptCount = 0
    private var keptBytes = 0L

    // ── output: [0, outLen) written since the last take ─────────────────────────────────────────────────────────────
    private val outBuf: PlatformBuffer = BufferFactory.managed().allocate(outputCapacity.bytes)
    private var outLen = 0
    private var roomNow = 0
    private var flushWrote = false
    private val cutAt = IntArray(MARKS)
    private val cutOf = IntArray(MARKS)
    private var cuts = 0
    private var ourEnd = Phase.Open

    // ── the link ──────────────────────────────────────────────────────────────────────────────────────────────────
    private var opened = false
    private var ended = false
    private var asked: Next = Next.Idle
    private var busy = 0
    private var wakePending = false

    /** The thread that first ran this link's machine: the machine is not thread-safe, and a test drives it from one thread only. */
    private var drivers: Drivers = Drivers.None

    /** Told the link's end once, after [Machine.onEnd]: how a [VirtualTransport] answers its dial. */
    internal var onEnded: (Failure) -> Unit = NoOne

    /** Told of every turn of the machine and of the link's end, before [onEnded]: how an explorer of orders sees which links an event reached. */
    internal var seen: LinkSeen = LinkSeen.Nobody

    /** When the machine asked to be woken, while its link is up; [NEVER] when it did not. */
    internal val wakesAt: Long
        get() = if (ended || !opened) NEVER else asked.fold({ NEVER }, { it.raw }, { NEVER }, { NEVER })

    /**
     * Takes what was written since the last take, run by run: the bytes up to the machine's `Mark.Finished`, and whether it is there. Other
     * cuts are the machine's own and no link of bytes carries them.
     */
    internal fun takeRun(): Pair<ReadBuffer, Mark> {
        val mark = if (cuts > 0 && cutOf[cuts - 1] == Mark.Finished.raw) Mark.Finished else Mark.None
        return writtenBytes() to mark
    }

    /** Whether anything was written or cut since the last take. */
    internal val hasOutput: Boolean get() = outLen > 0 || cuts > 0

    /** What can be told of the link in one line, the same after the same calls. */
    internal fun look(): String =
        "unread ${tail - head}, kept $keptCount, wrote $wroteEver, want $want, next $lastNext, " + if (ended) "ended" else "up"

    /** The largest number of bytes the layer below held for the machine at once. */
    public var heldHighWater: Int = 0
        private set

    /** Bytes discarded because they arrived after the machine answered `Want.stop`. */
    public var discardedBytes: Long = 0
        private set

    /** How many times [Machine.onBytes] was called. */
    public var offers: Long = 0
        private set

    /** The machine's last answer to [Machine.onBytes]. */
    public val lastWant: Want get() = want

    /** The machine's last answer to [Machine.onFlush]. */
    public var lastNext: Next = Next.Idle
        private set

    /** Kept slices not yet released. */
    public val keptOutstanding: Int get() = keptCount

    /** Bytes held for the machine now: unread plus kept. */
    public val held: Long get() = (tail - head) + keptBytes

    /** Whether [Machine.onEnd] has run. */
    public val isEnded: Boolean get() = ended

    /** Whether the machine refused input (`Want.stop`) or aborted (`Next.abort`). */
    public val hasRefused: Boolean get() = refusedBy != NOT_REFUSED

    private var refusedBy = NOT_REFUSED

    /** The session under the harness when there is one is told what the link moved, as a pump tells it. */
    private fun moves(): LinkMoves = if (machine is Driven) machine.moves else LinkMoves.Unwatched

    private var wroteEver = 0L

    private val inlet =
        object : Inlet {
            override val bytes: ReadBuffer
                get() =
                    when {
                        metering == Metering.Examined -> lentSeen
                        lending == Lending.Unchecked -> inView
                        else -> lentView
                    }

            override fun keep(length: Int): ByteSegments = keepSlice(length, Uncounted)

            override fun keep(
                length: Int,
                credit: Credit,
            ): ByteSegments = keepSlice(length, credit)
        }

    private val outlet =
        object : Outlet {
            override val readsStarved: Boolean get() = this@MachineHarness.readsStarved

            override fun buffer(): WriteBuffer {
                if (ourEnd != Phase.Open) violation(ContractRule.WroteAfterFinished, "buffer() after cut(Mark.Finished)")
                return outBuf
            }

            override fun cut(mark: Mark) {
                if (ourEnd != Phase.Open) violation(ContractRule.WroteAfterFinished, "cut($mark) after cut(Mark.Finished)")
                if (cuts == MARKS) throw IllegalStateException("more than $MARKS cuts between takes; take the output sooner")
                cutAt[cuts] = outBuf.position()
                cutOf[cuts] = mark.raw
                cuts++
                if (mark == Mark.Finished) ourEnd = Phase.Finished
            }

            override fun link(
                body: ByteSegments,
                mark: Mark,
            ): Put {
                if (ourEnd != Phase.Open) violation(ContractRule.WroteAfterFinished, "link() after cut(Mark.Finished)")
                if (body.size.inWholeBytes > outBuf.remaining()) return Put.Full
                body.forEachRunInPlace { outBuf.write(it) }
                body.close()
                cut(mark)
                return Put.Taken
            }
        }

    /** Delivers [bytes] (from position to limit; consumed) as one turn. */
    public fun feed(bytes: ReadBuffer) {
        feed(bytes, Mark.None)
    }

    /** Delivers [text] as UTF-8, as one turn. */
    public fun feed(text: String) {
        feed(text.toReadBuffer(), Mark.None)
    }

    /** Delivers [bytes] (from position to limit; consumed) ending at [mark], as one turn. */
    public fun feed(
        bytes: ReadBuffer,
        mark: Mark,
    ) {
        openOnce()
        if (ended) throw IllegalStateException("feed after the link ended")
        if (peerFinished != Phase.Open) throw IllegalStateException("feed after the peer finished")
        val n = bytes.remaining()
        if (refusedBy != NOT_REFUSED) {
            discardedBytes += n
            bytes.position(bytes.limit())
        } else {
            append(bytes, n)
            if (mark != Mark.None) queueMark(mark)
        }
        if (mark == Mark.Finished) peerFinished = Phase.Finished
        turn()
    }

    /** The peer finishes its direction: an empty [feed] ending at [Mark.Finished]. */
    public fun finish() {
        feed(ReadBuffer.EMPTY_BUFFER, Mark.Finished)
    }

    /**
     * Sets the room the link has now to [bytes] and, as a host does when room appears, runs [Machine.onFlush]. As the
     * first action, it is the room the stream opens with.
     */
    public fun room(bytes: Int) {
        roomNow = bytes.coerceAtLeast(0)
        openOnce()
        if (!ended) turn()
    }

    /** Asks a machine that is a [Probe] for a probe now, then runs [Machine.onFlush]. */
    public fun probe() {
        openOnce()
        if (machine !is Probe) throw IllegalStateException("the machine is not a Probe")
        machine.probe(clock.now())
        if (!ended) turn()
    }

    /**
     * What the machine's outlet says of reads ([Outlet.readsStarved]): true as a lane says it that has every receive chunk held. A change is
     * followed by one flush, as the lane runs one when it turns.
     */
    public fun starveReads(starved: Boolean) {
        if (readsStarved == starved) return
        readsStarved = starved
        flush()
    }

    private var readsStarved = false

    /** Runs [Machine.onFlush] once, as after an operation ran or a place settled. */
    public fun flush(): Next {
        openOnce()
        if (!ended) turn()
        return lastNext
    }

    /** Moves the clock by [nanos]; when the machine's wake time has come, runs [Machine.onFlush]. */
    public fun advance(nanos: Long) {
        clock.advance(nanos)
        if (ended || !opened) return
        val due = asked.fold({ false }, { it.raw <= clock.now().raw }, { false }, { false })
        if (due) turn()
    }

    /** Runs [Machine.onFlush] once when the machine's wake time has come on the clock as it stands (the clock is moved by someone else). */
    internal fun wakeIfDue() {
        if (ended || !opened) return
        val due = asked.fold({ false }, { it.raw <= clock.now().raw }, { false }, { false })
        if (due) turn()
    }

    /** Ends the link with [end]; [Machine.onEnd] runs unless the link already ended. */
    public fun end(end: Failure) {
        openOnce()
        endOnce(end)
    }

    /** Ends the link as lost (no answer), the commonest unplanned end. */
    public fun lose() {
        end(End.Lost(LossKind.Other))
    }

    /**
     * The output written since the last take, as lower-case hex, with each cut shown in place as `|EndOfMessage|` or
     * `|Finished|`. Clears it.
     */
    public fun writtenHex(): String {
        val out = StringBuilder()
        var cut = 0
        for (i in 0 until outLen) {
            while (cut < cuts && cutAt[cut] == i) out.append('|').append(markName(cutOf[cut++])).append('|')
            val b = outBuf[i].toInt() and 0xff
            out.append(HEX[b ushr 4]).append(HEX[b and 0xf])
        }
        while (cut < cuts) out.append('|').append(markName(cutOf[cut++])).append('|')
        discardOutput()
        return out.toString()
    }

    /** The output written since the last take, as a buffer the caller owns (cuts not shown). Clears it. */
    public fun writtenBytes(): ReadBuffer {
        val copy = BufferFactory.managed().allocate(outLen.bytes)
        outBuf.position(0)
        outBuf.setLimit(outLen)
        copy.write(outBuf)
        copy.resetForRead()
        discardOutput()
        return copy
    }

    /** The output written since the last take, as UTF-8 text (cuts not shown). Clears it. */
    public fun written(): String {
        outBuf.position(0)
        outBuf.setLimit(outLen)
        val text = outBuf.readText(outLen)
        discardOutput()
        return text
    }

    /** Clears the output written since the last take without looking at it. Allocates nothing. */
    public fun discardOutput() {
        outLen = 0
        cuts = 0
        outBuf.position(0)
        outBuf.setLimit(outBuf.capacity)
    }

    /**
     * Offers what is unread again, as `Next.Reoffer` would, and answers whether the machine read any of it: if it did,
     * it had left bytes it could read waiting for new ones ([ContractRule.Stalled]).
     */
    internal fun readsWhenOfferedAgain(): Boolean {
        if (!opened || ended || tail == head) return false
        val before = progress
        reofferedAt = progress
        turn()
        return progress != before
    }

    /** Throws [ContractViolation] ([ContractRule.Leaked]) when a kept slice is still outstanding. */
    public fun assertNothingKept() {
        if (keptCount != 0) violation(ContractRule.Leaked, "$keptCount kept slices ($keptBytes bytes) not released")
    }

    // ── the host's turn ───────────────────────────────────────────────────────────────────────────────────────────

    private fun openOnce() {
        if (opened) return
        opened = true
        turn()
    }

    /** Runs the host's turn, then one more for each lane wake that arrived during it. */
    private fun turn() {
        oneThread()
        seen.turned()
        busy++
        try {
            turnOnce()
            while (wakePending && !ended) {
                wakePending = false
                turnOnce()
            }
        } finally {
            busy--
        }
    }

    /** A lane wake (an op submitted, a place settled): a turn now, or after the one running. Same thread only. */
    internal fun wakeTurn() {
        if (!opened || ended) return
        oneThread()
        if (busy > 0) {
            wakePending = true
        } else {
            turn()
        }
    }

    /**
     * A machine is driven by one thread. A second one (a real dispatcher or clock under a virtual-time test) would run it while the
     * test does, and the failure would show as a contract violation of the machine, far from its cause.
     */
    private fun oneThread() {
        val now = currentThreadKey()
        val state = drivers
        drivers =
            when (state) {
                Drivers.None -> Drivers.One(now)
                is Drivers.One ->
                    if (state.thread == now) {
                        state
                    } else {
                        Drivers.Refused(
                            IllegalStateException(
                                "the machine of this link was driven from a second thread (first ${state.thread}, then $now): " +
                                    "a test with a link runs it on one thread, so give what it opens the test's dispatcher and virtual clocks",
                            ),
                        )
                    }
                is Drivers.Refused -> state
            }
        // The second thread's own caller may swallow the throw (a shutdown reports it as unfinished): the driver's next call shows it.
        val after = drivers
        if (after is Drivers.Refused) throw after.why
    }

    /** Which threads drove the machine: none yet, one, or a second one too (the reason it was refused). */
    private sealed interface Drivers {
        object None : Drivers

        class One(
            val thread: Long,
        ) : Drivers

        class Refused(
            val why: IllegalStateException,
        ) : Drivers
    }

    private fun turnOnce() {
        var rounds = 0
        // An event reached the machine: what it holds is offered again, once.
        if (holding == HoldState.Parked) holding = HoldState.Offering
        while (!ended) {
            val before = progress
            offer()
            if (ended) return
            flushOnce()
            val released = holding == HoldState.Released
            if (released) holding = HoldState.Offering
            // A re-offer always gets its offer and the flush after it; the progress rule bounds a chain of them.
            if (reofferedAt != NO_REOFFER) continue
            if (!released || !hasOfferable()) return
            // The lane's rule: a hold that no flush could relieve (nothing read, nothing written, the outlet closed or output not yet taken) waits for the next
            // event, room or a deadline instead of being offered again; with room available it is a spin, as before.
            if (before == progress && !flushWrote && (roomNow == 0 || outLen > 0)) {
                holding = HoldState.Parked
                return
            }
            if (++rounds > MAX_ROUNDS) violation(ContractRule.Spin, "Want.Hold answered $MAX_ROUNDS times in one turn")
        }
    }

    private fun hasOfferable(): Boolean = tail > head || marksCount > 0

    private fun offer() {
        while (!ended && refusedBy == NOT_REFUSED && holding == HoldState.Offering) {
            val unread = tail - head
            val markPending = marksCount > 0
            if (unread == 0 && !markPending) return
            val wanted = want.fold({ freshBytes > 0 || reofferedAt != NO_REOFFER }, { unread >= it.toIntClamped() }, { true }, { false })
            if (!wanted && !markPending) return
            val limit = if (markPending) markAt[marksFirst] else tail
            val mark = if (markPending) markOfRaw(markOf[marksFirst]) else Mark.None
            val offered = limit - head
            inView.setLimit(limit)
            inView.position(head)
            freshBytes = 0
            offers++
            if (metering == Metering.Shown) WorkMeter.offered(offered)
            inSeen.take()
            val answer = machine.onBytes(inlet, mark, clock.now())
            callNumber++
            if (metering == Metering.Examined) WorkMeter.offeredExamined(inSeen.take())
            val at = inView.position()
            if (at < head || at > limit) {
                violation(ContractRule.ReadPastOffered, "position $at outside the offered [$head, $limit)")
            }
            val consumed = at - head
            head = at
            if (consumed > 0 || markPending) progress++
            if (markPending) dropMark()
            want = answer
            answer.fold({ }, { }, { holding = HoldState.Held }, { refuse() })
            val left = tail - head
            val spins = answer.fold({ false }, { it <= left.bytes }, { false }, { false })
            if (spins && consumed == 0 && offered > 0) {
                violation(
                    ContractRule.Spin,
                    "Want.atLeast(${answer.fold({ 0 }, { it }, { 0 }, { 0 })}) with $left bytes unread and none read",
                )
            }
            if (!spins && !(marksCount > 0)) return
        }
    }

    private fun refuse() {
        refusedBy = REFUSED
        discardedBytes += tail - head
        head = tail
        marksCount = 0
    }

    private fun flushOnce() {
        if (ended) return
        outBuf.position(outLen)
        val room = minOf(roomNow, outBuf.capacity - outLen)
        outBuf.setLimit(outLen + room)
        val follows = reofferedAt
        reofferedAt = NO_REOFFER
        WorkMeter.flushed()
        val next = machine.onFlush(outlet, clock.now())
        val at = outBuf.position()
        if (at < outLen || at > outLen + room) violation(ContractRule.WrotePastRoom, "wrote to $at with room [$outLen, ${outLen + room})")
        roomNow -= at - outLen
        flushWrote = at > outLen
        // This link takes what the machine writes at once: what it cannot take is room it never gave.
        if (flushWrote) {
            wroteEver += at - outLen
            moves().left(wroteEver, wroteEver)
        }
        outLen = at
        outBuf.setLimit(outBuf.capacity)
        lastNext = next
        asked = next
        if (holding == HoldState.Held) holding = HoldState.Released
        next.fold({ }, { }, {
            if (follows == progress) {
                violation(ContractRule.Spin, "Next.Reoffer answered after a re-offer that read no byte and was handed no mark")
            }
            reofferedAt = progress
        }, { code ->
            refusedBy = REFUSED
            endOnce(End.WeReset(code))
        })
        if (!ended && peerFinished == Phase.Finished && marksCount == 0 && ourEnd == Phase.Finished) {
            endOnce(End.PeerFinished)
        }
    }

    private fun endOnce(end: Failure) {
        if (ended) return
        ended = true
        seen.ended(end)
        machine.onEnd(end, clock.now())
        onEnded(end)
    }

    // ── input storage ────────────────────────────────────────────────────────────────────────────────────────────

    private fun append(
        bytes: ReadBuffer,
        n: Int,
    ) {
        if (tail + n > holdBound) compact()
        if (tail + n > holdBound || (tail - head) + keptBytes + n > holdBound) {
            violation(
                ContractRule.HeldPastBound,
                "${tail - head} unread + $keptBytes kept + $n arriving > the hold bound $holdBound",
            )
        }
        inBuf.position(tail)
        inBuf.setLimit(holdBound)
        inBuf.write(bytes)
        tail += n
        freshBytes += n
        if (n > 0) moves().arrived()
        val nowHeld = ((tail - head) + keptBytes).toInt()
        if (nowHeld > heldHighWater) heldHighWater = nowHeld
    }

    /** Moves the unread bytes down to just above the highest kept byte (or to zero). Kept bytes never move. */
    private fun compact() {
        var floor = 0
        for (i in 0 until pool.size) {
            val k = pool[i]
            if (k.isOut && k.end > floor) floor = k.end
        }
        if (floor >= head) return
        val shift = head - floor
        for (i in head until tail) inBuf[i - shift] = inBuf[i]
        for (m in 0 until marksCount) {
            val slot = (marksFirst + m) % MARKS
            markAt[slot] -= shift
        }
        head -= shift
        tail -= shift
    }

    private fun queueMark(mark: Mark) {
        if (marksCount == MARKS) throw IllegalStateException("more than $MARKS marks unread")
        val slot = (marksFirst + marksCount) % MARKS
        markAt[slot] = tail
        markOf[slot] = mark.raw
        marksCount++
    }

    private fun dropMark() {
        marksFirst = (marksFirst + 1) % MARKS
        marksCount--
    }

    // ── kept slices ──────────────────────────────────────────────────────────────────────────────────────────────

    private fun keepSlice(
        length: Int,
        credit: Credit,
    ): ByteSegments {
        val at = inView.position()
        if (length < 0 || length > inView.remaining()) {
            violation(ContractRule.KeptPastOffered, "keep($length) with ${inView.remaining()} unread")
        }
        if (poolFree == 0) grow()
        val k = pool[--poolFree]
        k.lend(at, at + length, credit)
        inView.position(at + length)
        keptCount++
        keptBytes += length
        return byteSegmentsOfChunk(k)
    }

    /** Doubles the pool: the new slices are free below, the lent ones move up. Allocates only past the high-water mark. */
    private fun grow() {
        val old = pool
        pool = Array(old.size * 2) { i -> if (i < old.size) PooledKept(this, wholeView(inBuf)) else old[i - old.size] }
        poolFree = old.size
    }

    /**
     * This harness's lane wake: a turn now, or after the one running. What a release of a slice kept with a [Credit]
     * calls, and what a pump hands `Carrier.carry`, so a carrier under test is built with it.
     */
    public val wake: LaneWake = LaneWake { wakeTurn() }

    internal fun released(k: PooledKept) {
        keptCount--
        keptBytes -= k.end - k.start
        var i = 0
        while (pool[i] !== k) i++
        pool[i] = pool[poolFree]
        pool[poolFree++] = k
    }

    internal fun violation(
        rule: ContractRule,
        detail: String,
    ): Nothing = throw ContractViolation(rule, detail)

    private enum class HoldState { Offering, Held, Released, Parked }

    private enum class Phase { Open, Finished }

    internal companion object {
        /** No wake asked for. */
        internal const val NEVER = Long.MAX_VALUE
        private const val DEFAULT_BOUND = 64 * 1024
        private const val MARKS = 1024
        private const val MAX_ROUNDS = 10_000
        private const val NO_REOFFER = -1L
        private const val NOT_REFUSED = 0
        private const val REFUSED = 1
        private val HEX = "0123456789abcdef".toCharArray()
        private val NoOne: (Failure) -> Unit = { }

        private fun wholeView(buffer: PlatformBuffer): PlatformBuffer {
            buffer.position(0)
            buffer.setLimit(buffer.capacity)
            return buffer.slice()
        }

        private fun markName(raw: Int): String = markOfRaw(raw).toString().removePrefix("Mark.")

        private fun markOfRaw(raw: Int): Mark =
            when (raw) {
                Mark.EndOfMessage.raw -> Mark.EndOfMessage
                Mark.Finished.raw -> Mark.Finished
                else -> Mark.None
            }
    }
}

/** Who watches a link of a world whose orders are explored. */
internal interface LinkSeen {
    fun turned()

    fun ended(end: Failure)

    object Nobody : LinkSeen {
        override fun turned() = Unit

        override fun ended(end: Failure) = Unit
    }
}

/** The credit of a slice kept without one: a release adds nothing to it and wakes nobody. */
private val Uncounted = Credit()

/**
 * The one run of a kept [ByteSegments] from the harness's pool: a whole-buffer view narrowed to the kept bytes. The
 * segments free it ([freeNativeMemory]) once, when they are closed or read past; that is the release.
 */
internal class PooledKept(
    private val harness: MachineHarness,
    private val view: PlatformBuffer,
) : PlatformBuffer by view,
    BufferWrapper,
    CreditedRun {
    /** The kept bytes' own memory, as a slice kept from the real lane leads to it. */
    override fun wrapped(): PlatformBuffer = view

    var start = 0
        private set
    var end = 0
        private set
    private var lent = 0
    private var credit: Credit = Uncounted

    val isOut: Boolean get() = lent == 1

    fun lend(
        from: Int,
        to: Int,
        credit: Credit,
    ) {
        start = from
        end = to
        this.credit = credit
        lent = 1
        view.setLimit(to)
        view.position(from)
    }

    override fun payCreditNow() {
        val to = credit
        if (to === Uncounted) return
        credit = Uncounted
        to.released((end - start).bytes, harness.wake)
    }

    override fun freeNativeMemory() = release()

    private fun release() {
        // The segments free their run once, however often they are closed: a second release is the harness's own bug.
        check(lent == 1) { "a kept slice of ${end - start} bytes freed twice by its segments" }
        lent = 0
        // Read before the slice goes back to the pool, where the next keep may lend it with another credit.
        val to = credit
        val length = end - start
        harness.released(this)
        if (to !== Uncounted) to.released(length.bytes, harness.wake)
    }
}
