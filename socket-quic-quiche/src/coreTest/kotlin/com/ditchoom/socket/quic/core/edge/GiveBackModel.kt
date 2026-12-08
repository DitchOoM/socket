@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Landed
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** When the sweep takes an idle buffer back: as production does, only while nobody has it, or whoever has it. */
internal enum class Sweeps { WhileNobodyHasIt, WhoeverHasIt }

/**
 * The real [ReadHoldCell] and [LentBytes] over [ModelMemory]: the loop takes a buffer to read into and lends it once it
 * read something; the block takes all or keeps some and returns; the sweep, on the loop, takes back a buffer nobody has
 * that holds nothing and saw no byte since its last visit; the stream stops, ends, or the connection ends. A buffer is
 * out while the stream is busy, and two sweeps with nothing kept and no block have it none.
 */
internal class GiveBackModel(
    private val sweeping: Sweeps = Sweeps.WhileNobodyHasIt,
) : ReadHoldCell() {
    val memory = ModelMemory()
    private val bytes = LentBytes(memory)
    private val blockHas = AtomicInt(0)

    /** The loop runs for a read that waits: quiche has [count] bytes for it. */
    fun loopReads(count: Int) {
        if (now() !is ReadHold.Idle) return
        if (bytes.from == bytes.until) bytes.holds(0, 0)
        bytes.ready()
        memory.touched(bytes.lent())
        bytes.holds(bytes.from, bytes.until + count)
        val kept = keptCount()
        if (kept == 0) return
        bytes.shows(bytes.from, bytes.until)
        if (moved(ReadHold.Idle, ReadHold.Lent)) blockHas.store(1)
    }

    /** The block takes [take] of the bytes it has, keeps the rest, and returns. */
    fun blockReturns(take: Int) {
        if (blockHas.load() == 0) return
        val lent = bytes.lent()
        memory.touched(lent)
        lent.position(minOf(lent.position() + take, lent.limit()))
        bytes.left(Unread.Kept)
        blockHas.store(0)
        bytes.fit(0, LentBytes.ROOM)
        returned()
    }

    /** The loop's sweep visits the stream: see [ReadLend.visit]. */
    fun sweeps() {
        val fresh = bytes.usedSince() == Arrival.Came
        val take =
            when (sweeping) {
                Sweeps.WhoeverHasIt -> !fresh
                Sweeps.WhileNobodyHasIt -> (now() is ReadHold.Idle || now() is ReadHold.Waiting) && !fresh && !bytes.keeps()
            }
        if (take && bytes.isHeld()) bytes.giveBack()
    }

    /** The loop met the stream's end. */
    fun streamEnds() {
        spent(FINISHED)
    }

    fun end() = connectionEnded()

    fun stop() = letGo()

    /** The loop runs a move the stream asked of it. */
    fun runs() {
        if (now() is ReadHold.Leaving) leave()
    }

    /** With nothing running: what is wrong with the memory, or the empty string. */
    fun wrong(): String {
        runs()
        sweeps()
        sweeps()
        val out = memory.out()
        return when {
            memory.gaveBackTwice() > 0 -> "a buffer went back twice"
            memory.touchedLate() > 0 -> "a buffer was used after it went back"
            blockHas.load() == 0 && keptCount() == 0 && out > 0 && now() !is ReadHold.Lent ->
                "$out buffers are out with nothing to read after two sweeps"
            (now() is ReadHold.Left || now() is ReadHold.Spent) && out > 0 -> "$out buffers never went back"
            else -> ""
        }
    }

    override fun keptCount(): Int = bytes.until - bytes.from

    override fun showsKept(): ReadNext = bytes.answer

    override fun giveBack() = bytes.giveBack()

    override fun keptAtEnd() = Unit

    override fun readReturned() = Unit

    override fun toLoop() = Unit

    override fun afterEnd(need: Int): ReadNext = ReadNext.Closed

    override fun unmetAfterEnd(): ReadNext = ReadNext.Closed

    override fun woken(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
    ): Landed = Landed.Late

    override fun wokenAtEnd(waiting: ReadHold.Waiting): Landed = Landed.First

    private companion object {
        val FINISHED = readEndOf(com.ditchoom.socket.quic.ScopedRead.End.PeerFinished)
    }
}
