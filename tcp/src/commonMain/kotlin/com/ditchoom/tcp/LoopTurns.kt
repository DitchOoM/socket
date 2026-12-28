@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A connection's [LoopTurns], once a handler of it was resumed. */
internal sealed interface Turns {
    data object NoneYet : Turns
}

/** Where [LoopTurns] run. */
internal interface TurnRunner {
    /** [turns] run once more, later and never inside this call: on the connection's thread, or on a worker when that thread is gone. */
    fun ask(turns: Runnable)

    /** One resumption, now. What it throws ends its connection. */
    fun resume(block: Runnable)
}

/**
 * The resumptions of a connection's handlers that go on on the connection's thread, in the order they came. One turn of that thread runs at
 * most [InlineRun.LONGEST] of them, or as many as fit in the policy's turn budget, and the rest wait for its next turn: a handler with any
 * number of children leaves the thread to the other connections in between.
 *
 * [add] is for the connection's thread. The turns run one at a time: there, or on a worker once the thread is gone, also while that thread
 * adds its last ones. [count] says it all: who takes it from 0 asks for a turn, and a turn that leaves some asks for the next.
 */
internal class LoopTurns(
    private val clock: Clock,
    private val policy: DecodePolicy,
    private val runner: TurnRunner,
) : Turns,
    Runnable {
    @Suppress("UNDELIVERED_ELEMENT") // Every resumption added is counted, and a turn follows until none is left.
    private val waiting = Channel<Runnable>(Channel.UNLIMITED)
    private val count = AtomicInt(0)

    fun add(block: Runnable) {
        waiting.trySend(block)
        if (count.addAndFetch(1) == 1) runner.ask(this)
    }

    override fun run() {
        val began = clock.now().raw
        var ran = 0
        try {
            do {
                val block = waiting.tryReceive().getOrNull() ?: break
                ran++
                runner.resume(block)
            } while (ran < count.load() && ran < InlineRun.LONGEST && clock.now().raw - began < policy.turnBudgetNanos)
        } finally {
            // Whatever became of this turn, those that wait have theirs.
            if (count.addAndFetch(-ran) > 0) runner.ask(this)
        }
    }
}
