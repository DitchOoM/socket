package com.ditchoom.io.chunk

import com.ditchoom.io.InternalIoApi

/**
 * What the last read's block did with its bytes, so that one that used none is not run again on the same bytes: it waits
 * for more ([needed]), and once no more can come it runs one last time ([LastRun]). Touched only by whoever has the
 * link's reading turn.
 */
@InternalIoApi class UnusedBytes {
    /** The run of a block after the link ended: still to come, the one running, or done without using a byte. */
    private enum class LastRun { ToCome, Running, Done }

    private enum class Block { Returned, Threw }

    private var lent = 0
    private var unused = 0
    private var block = Block.Returned
    private var lastRun = LastRun.ToCome

    /** The fewest held bytes a block runs on while more may come. */
    val needed: Int get() = unused + 1

    /** Whether the bytes held may be lent though no more will come. */
    val lastRunIsLeft: Boolean get() = lastRun != LastRun.Done

    /** A block runs on [bytes] bytes, and more may follow them. */
    fun lend(bytes: Int) {
        lent = bytes
        block = Block.Returned
    }

    /** A block runs on [bytes] bytes, the last there are. */
    fun lendLast(bytes: Int) {
        lend(bytes)
        lastRun = LastRun.Running
    }

    /** The block threw: it did not choose to use nothing, so what it left is the next read's at once. */
    fun threw() {
        block = Block.Threw
    }

    /** The block is over, with [left] bytes not used. */
    fun over(left: Int) {
        when {
            left < lent || block == Block.Threw -> used()
            else -> {
                unused = left
                if (lastRun == LastRun.Running) lastRun = LastRun.Done
            }
        }
    }

    /** Held bytes were used: what is left may be lent at once. */
    fun used() {
        unused = 0
        lastRun = LastRun.ToCome
    }
}
