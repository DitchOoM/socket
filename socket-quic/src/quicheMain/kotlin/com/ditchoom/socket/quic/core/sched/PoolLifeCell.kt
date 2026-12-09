@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What [PoolLifeCell.enter] did. */
internal enum class Joined {
    /** The pool's first use: it starts. */
    First,
    Again,

    /** The pool takes no more uses. */
    Refused,
}

/** Whether a [PoolLifeCell.leave] or a stop ended the pool: told to the one caller that did. */
internal enum class PoolEnding { Ended, NotByThis }

/** A pool's [PoolLife]. Any thread; every change is one compare-and-set. */
@Published
internal class PoolLifeCell {
    private val life = AtomicReference<PoolLife>(PoolLife.Unstarted)

    fun load(): PoolLife = life.load()

    fun enter(): Joined {
        while (true) {
            val now = life.load()
            val next =
                when (now) {
                    is PoolLife.Unstarted -> PoolLife.Running(Uses.None.added())
                    is PoolLife.Running -> PoolLife.Running(now.uses.added())
                    is PoolLife.Stopping, is PoolLife.Stopped -> return Joined.Refused
                }
            if (life.compareAndSet(now, next)) return if (now is PoolLife.Unstarted) Joined.First else Joined.Again
        }
    }

    /** A use ends. One with no [enter] changes nothing, and nor does one that outlived the pool. */
    fun leave(): PoolEnding {
        while (true) {
            val now = life.load()
            val next =
                when (now) {
                    is PoolLife.Running ->
                        when (val left = now.uses.removed()) {
                            is Removed.Unbalanced -> return PoolEnding.NotByThis
                            is Removed.Last -> PoolLife.Running(Uses.None)
                            is Removed.Left -> PoolLife.Running(left.uses)
                        }
                    is PoolLife.Stopping ->
                        when (val left = now.uses.removed()) {
                            is Removed.Unbalanced -> return PoolEnding.NotByThis
                            is Removed.Last -> PoolLife.Stopped
                            is Removed.Left -> PoolLife.Stopping(left.uses)
                        }
                    is PoolLife.Unstarted, is PoolLife.Stopped -> return PoolEnding.NotByThis
                }
            if (life.compareAndSet(now, next)) return endingOf(next)
        }
    }

    /** The pool stops, once no use is left: its threads run what those uses still hand it. */
    fun stop(): PoolEnding {
        while (true) {
            val now = life.load()
            val next =
                when (now) {
                    is PoolLife.Unstarted -> PoolLife.Stopped
                    is PoolLife.Running -> if (now.uses == Uses.None) PoolLife.Stopped else PoolLife.Stopping(now.uses)
                    is PoolLife.Stopping, is PoolLife.Stopped -> return PoolEnding.NotByThis
                }
            if (life.compareAndSet(now, next)) return endingOf(next)
        }
    }

    /** The thread that ran the pool is gone: the pool is stopped now, whatever still uses it. */
    fun end(): PoolEnding = if (life.exchange(PoolLife.Stopped) is PoolLife.Stopped) PoolEnding.NotByThis else PoolEnding.Ended

    private fun endingOf(now: PoolLife): PoolEnding = if (now is PoolLife.Stopped) PoolEnding.Ended else PoolEnding.NotByThis
}
