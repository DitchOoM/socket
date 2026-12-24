@file:OptIn(ExperimentalAtomicApi::class, InternalCoroutinesApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.currentThreadId
import com.ditchoom.quic.quiche.tape.CallSink
import com.ditchoom.quic.quiche.tape.OverlapGuard
import com.ditchoom.quic.quiche.tape.TapeIoOp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** Which of the things that could run next runs next, in a simulation of two ends on one thread. */
internal sealed interface TurnOrder {
    /**
     * The order every simulation has unless its test names another. At each virtual time: what is due on the link arrives, waits that
     * ran out are woken, the server's loop passes, the client's loop passes, then the coroutines run, the one ready longest first. No
     * other thing decides it, so a test runs the same way every time.
     */
    data object Stated : TurnOrder

    /** Each choice drawn from [seed]: which party of a round goes next, and which of the ready coroutines. One seed is one order. */
    class Seeded(
        val seed: Long,
    ) : TurnOrder

    /**
     * Each choice from a list, a number of what could go next (0 is what [Stated] would take), and [Stated] once the list ran out: a race
     * forced by hand, or the order a tape holds.
     */
    class Picked(
        val picks: List<Int>,
    ) : TurnOrder
}

/** Who takes a turn in a round, in [TurnOrder.Stated]'s order. */
internal enum class Party { Server, Client, Coroutines }

/**
 * The one thread of a simulation and what runs on it next: the two loops, which its driver passes, and the coroutines, which it runs
 * through [dispatcher]. Everything goes through [order]; each choice an order other than [TurnOrder.Stated] makes is told to [sink], so a
 * tape holds it. A call or a resumption that comes from another thread is kept in [strays]: the simulation's order would not be its own.
 */
internal class SimTurns(
    order: TurnOrder,
    private val sink: CallSink?,
) : OverlapGuard {
    private val owner = currentThreadId()
    private val chooser: Chooser =
        when (order) {
            TurnOrder.Stated -> Chooser.First
            is TurnOrder.Seeded -> Chooser.Drawn(Random(order.seed))
            is TurnOrder.Picked -> Chooser.Listed(order.picks)
        }
    private val strayed = AtomicReference<List<String>>(emptyList())

    /** What other threads did in this simulation, by name; empty for one that ran on its thread alone. */
    fun strays(): List<String> = strayed.load()

    /** Which of [of] things that could go next goes: 0 is the one the stated order takes. */
    fun pick(of: Int): Int =
        when (chooser) {
            Chooser.First -> 0
            is Chooser.Drawn -> told(of, if (of > 1) chooser.random.nextInt(of) else 0)
            is Chooser.Listed -> told(of, chooser.next(of))
        }

    private fun told(
        of: Int,
        picked: Int,
    ): Int {
        if (of < 2 || sink == null) return picked
        sink.open(TapeIoOp.TURN)
        sink.arg(of.toLong())
        sink.answer(picked.toLong())
        sink.close(false)
        return picked
    }

    /** One round: each party goes once, [server] and [client] passing their loops and the coroutines running [yields] times. */
    suspend inline fun round(
        yields: Int,
        server: () -> Unit,
        client: () -> Unit,
    ) {
        var left = EVERY_PARTY
        while (left != 0) {
            val party = partyAt(left, pick(left.countOneBits()))
            left = left and (1 shl party.ordinal).inv()
            when (party) {
                Party.Server -> server()
                Party.Client -> client()
                Party.Coroutines -> repeat(yields) { yield() }
            }
        }
    }

    /** The [index]th party of the set [left], a bit for each in [Party]'s order. */
    fun partyAt(
        left: Int,
        index: Int,
    ): Party {
        var rest = left
        repeat(index) { rest = rest and (rest - 1) }
        return Party.entries[rest.countTrailingZeroBits()]
    }

    /** Runs [body] with its coroutines, and those they start, on this simulation's thread and in its order. */
    suspend fun <T> run(body: suspend CoroutineScope.() -> T): T {
        val thread = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
        return withContext(TurnDispatcher(thread, thread as Delay), body)
    }

    /**
     * Waits for what the core has done on a thread that is not the simulation's by design, an application's own code it calls off the
     * loop: [wait] is answered from there. What is ready here runs first and nothing runs meanwhile, so the wait has one place in the
     * order however long the other thread takes. A coroutine of [run], with no loop inside a pass.
     */
    suspend fun <T> outside(wait: suspend () -> T): T {
        val mine = currentCoroutineContext()[ContinuationInterceptor] as TurnDispatcher
        while (mine.othersReady()) yield()
        return withContext(mine.thread) { wait() }
    }

    /** Whether a coroutine of [run], other than the caller, could go on now. */
    suspend fun othersReady(): Boolean = (currentCoroutineContext()[ContinuationInterceptor] as? TurnDispatcher)?.othersReady() ?: false

    private fun here(what: String): Boolean {
        val caller = currentThreadId()
        if (caller == owner) return true
        stray("$what on thread $caller")
        return false
    }

    private fun stray(what: String) {
        while (true) {
            val was = strayed.load()
            if (was.size >= STRAYS_KEPT || strayed.compareAndSet(was, was + what)) return
        }
    }

    /** A call on quiche for the connection or config [key]: it must come from the simulation's thread. */
    override fun enter(
        key: Long,
        op: String,
    ): Boolean = here(op)

    override fun leave(
        key: Long,
        owned: Boolean,
    ) = Unit

    private sealed interface Chooser {
        data object First : Chooser

        class Drawn(
            val random: Random,
        ) : Chooser

        class Listed(
            private val picks: List<Int>,
        ) : Chooser {
            private var at = 0

            fun next(of: Int): Int {
                if (of < 2) return 0
                val pick = picks.getOrElse(at++) { 0 }
                check(pick in 0 until of) { "pick $at of the order is $pick, and $of things could go next" }
                return pick
            }
        }
    }

    /**
     * The simulation's coroutines on [thread], the thread its test runs on: each that gets ready asks [thread] for one step, and the step
     * runs the one [pick] names. In the stated order that is the one ready longest, as on [thread] alone.
     */
    private inner class TurnDispatcher(
        val thread: CoroutineDispatcher,
        delay: Delay,
    ) : CoroutineDispatcher(),
        Delay by delay {
        private val ready = ArrayDeque<Runnable>()
        private val step = Runnable { ready.removeAt(pick(ready.size)).run() }

        /** Whether a coroutine other than the one running could go on now. */
        fun othersReady(): Boolean = ready.isNotEmpty()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (here("a coroutine was resumed")) {
                ready.addLast(block)
                thread.dispatch(context, step)
            } else {
                // Not this thread's to queue: it runs when the thread takes it, and the simulation is told.
                thread.dispatch(context, block)
            }
        }
    }

    private companion object {
        const val STRAYS_KEPT = 8
    }
}

/** Every party of a round, a bit for each in [Party]'s order. */
internal const val EVERY_PARTY = 0b111
