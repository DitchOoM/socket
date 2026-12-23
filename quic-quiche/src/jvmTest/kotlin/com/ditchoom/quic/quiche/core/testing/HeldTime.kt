package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.clearThreadVirtualTime
import com.ditchoom.quic.quiche.core.edge.CORE_TEST_IDLE
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.monotonicNanos
import com.ditchoom.quic.quiche.setThreadVirtualTimeNanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * One client's time, its loop's and libquiche's alike: the host's clock until [hold], and from then a time that moves
 * only by [advance], so every deadline the loop and quiche compute after it is a function of the work done and the time
 * the test gives, not of how the host scheduled the threads. Hand [api] to the connect and this clock to its loop set.
 *
 * [api] forwards every call to [real] with quiche's caller-clock set to this clock on the calling thread for the call
 * alone, whichever thread makes it (the setup lane, the loop, a caller serving in place); no pin is bound to it, so the
 * loop pins nothing and paces nothing on quiche's stamps, as for any clock of its own.
 */
internal class HeldTime(
    private val real: QuicheApi,
) : LoopClock {
    /** [UNHELD]: the host's clock. */
    private val held = AtomicLong(UNHELD)

    val api: QuicheApi =
        Proxy.newProxyInstance(QuicheApi::class.java.classLoader, arrayOf(QuicheApi::class.java)) { _, method, args ->
            real.setThreadVirtualTimeNanos(now().value)
            try {
                method.invoke(real, *(args ?: NO_ARGS)).also { answer ->
                    // The connection's own timer, as the loop last read it: what a jump to "the next timer" moves by.
                    when (answer) {
                        is Long -> if (method.name.startsWith("connTimeoutNanos") && answer >= 0L) timer.set(answer)
                        is Duration -> if (method.name.startsWith("connTimeout-")) timer.set(answer.inWholeNanoseconds)
                    }
                }
            } catch (thrown: InvocationTargetException) {
                throw thrown.targetException
            } finally {
                real.clearThreadVirtualTime()
            }
        } as QuicheApi

    /** How long the connection's timer had left when it was last asked, or [NO_TIMER]. */
    private val timer = AtomicLong(NO_TIMER)

    /** How many times the clock jumped to the connection's timer: each one is a wait the network did not answer. */
    val jumps =
        java.util.concurrent.atomic
            .AtomicInteger()

    /**
     * Moves a held clock to the connection's next timer, by the timer's own time and by nothing else, and answers whether
     * there was one to move to. The test calls it only for a loop that is waiting for an answer the network lost.
     *
     * A connection with nothing in flight has only its idle limit, which a probe's timer is nowhere near: the peer has the next word, on the
     * host's clock, and a jump to the limit would end the operation whose answer is only late. The clock then stays.
     */
    fun jumpToTimer(): Boolean {
        val left = timer.get()
        if (left == NO_TIMER || left >= CORE_TEST_IDLE.inWholeNanoseconds / 2) return false
        if (!timer.compareAndSet(left, NO_TIMER)) return false
        advance(left.nanoseconds)
        jumps.incrementAndGet()
        return true
    }

    override fun now(): Nanos =
        when (val at = held.get()) {
            UNHELD -> Nanos(monotonicNanos())
            else -> Nanos(at)
        }

    override fun base(): ClockBase = ClockBase.Own

    /**
     * From now on the clock moves only by [advance]. A clock already held stays where it is: set to the host's time again, it
     * would jump by however long the work since the first [hold] took here, past the idle timeout on a loaded host.
     */
    fun hold() {
        held.compareAndSet(UNHELD, monotonicNanos())
    }

    val isHeld: Boolean get() = held.get() != UNHELD

    fun advance(by: Duration) {
        check(held.get() != UNHELD) { "the clock follows the host's until it is held" }
        held.addAndGet(by.inWholeNanoseconds)
    }

    private companion object {
        const val UNHELD = Long.MIN_VALUE
        const val NO_TIMER = -1L
        val NO_ARGS = arrayOf<Any?>()
    }
}

/**
 * Runs [operation] on a held clock, and when the network answers nothing for [quiet] of real time (a datagram was lost, and
 * no probe timeout can pass while nothing moves the clock) moves the clock to the connection's next timer, by that timer's
 * own time. [activity] counts the datagrams the client sent and received: it stops changing when the loop waits for an
 * answer. A jump is counted in [HeldTime.jumps]; the caller refuses to count an operation in which one happened. When the wait is for the
 * peer alone nothing moves, and [peersTurn] hears it.
 */
internal suspend fun <T> HeldTime.rescuing(
    quiet: Duration,
    activity: () -> Long,
    peersTurn: () -> Unit = {},
    operation: suspend () -> T,
): T =
    coroutineScope {
        val watcher =
            launch(Dispatchers.Default) {
                var seen = activity()
                var since = System.nanoTime()
                while (isActive) {
                    delay(POLL)
                    val now = activity()
                    if (now != seen) {
                        seen = now
                        since = System.nanoTime()
                    } else if (System.nanoTime() - since >= quiet.inWholeNanoseconds) {
                        if (!jumpToTimer()) peersTurn()
                        since = System.nanoTime()
                    }
                }
            }
        try {
            operation()
        } finally {
            watcher.cancel()
        }
    }

private val POLL = 10.milliseconds
