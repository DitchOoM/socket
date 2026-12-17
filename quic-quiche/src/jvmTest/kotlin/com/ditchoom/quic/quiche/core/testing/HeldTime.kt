package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.clearThreadVirtualTime
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.monotonicNanos
import com.ditchoom.quic.quiche.setThreadVirtualTimeNanos
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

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
                method.invoke(real, *(args ?: NO_ARGS))
            } catch (thrown: InvocationTargetException) {
                throw thrown.targetException
            } finally {
                real.clearThreadVirtualTime()
            }
        } as QuicheApi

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

    fun advance(by: Duration) {
        check(held.get() != UNHELD) { "the clock follows the host's until it is held" }
        held.addAndGet(by.inWholeNanoseconds)
    }

    private companion object {
        const val UNHELD = Long.MIN_VALUE
        val NO_ARGS = arrayOf<Any?>()
    }
}
