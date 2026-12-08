@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Landed
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** When a model's block gives the empty buffer back: as production does, while it has it, or after it returned the stream. */
internal enum class GivesBack { WhileItHasIt, AfterItReturned }

/**
 * The real [ReadHoldCell] and [LentBytes] over [ModelMemory]: the loop takes a buffer to read into, gives one it read
 * nothing into back, and lends one it did; the block takes all or keeps some and returns; the stream stops, ends, or
 * the connection ends. A buffer is out only while the stream has bytes, a block has it, or the loop is reading.
 */
internal class GiveBackModel(
    private val givesBack: GivesBack = GivesBack.WhileItHasIt,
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
        bytes.restIfEmpty()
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
        when (givesBack) {
            GivesBack.WhileItHasIt -> {
                bytes.fit(0, LentBytes.ROOM)
                returned()
            }
            GivesBack.AfterItReturned -> {
                returned()
                bytes.fit(0, LentBytes.ROOM)
            }
        }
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
        val out = memory.out()
        return when {
            memory.gaveBackTwice() > 0 -> "a buffer went back twice"
            memory.touchedLate() > 0 -> "a buffer was used after it went back"
            blockHas.load() == 0 && keptCount() == 0 && out > 0 -> "$out buffers are out with nothing to read"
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
