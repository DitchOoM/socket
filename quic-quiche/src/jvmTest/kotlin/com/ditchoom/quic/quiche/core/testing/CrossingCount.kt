package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.QuicheApi
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.LongAdder

/**
 * Counts the calls the core makes into [QuicheApi], by function, on every thread: each is one crossing into native
 * code on JNI, FFM and cinterop alike. Counting is off until [start]; [stop] freezes it.
 */
internal class CrossingCount(
    real: QuicheApi,
) {
    /**
     * One count per function, made before anything is counted: a loop must not wait for another thread's first call of a function, which is what a
     * map that makes its entries on use has it do.
     */
    private val counts: Map<String, LongAdder> = QuicheApi::class.java.methods.associate { counted(it.name) to LongAdder() }

    @Volatile
    private var counting = false

    /**
     * The counting api. It is its own identity: `equals` and `hashCode` answer for the proxy, never for [real], because a
     * key that equals [real] one way and not the other breaks every map the core keys by api (the setup lane's shared
     * configs freed one still in use).
     */
    val api: QuicheApi =
        Proxy.newProxyInstance(QuicheApi::class.java.classLoader, arrayOf(QuicheApi::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> if (method.parameterCount == 1) return@newProxyInstance proxy === args[0]
                "hashCode" -> if (method.parameterCount == 0) return@newProxyInstance System.identityHashCode(proxy)
                "toString" -> if (method.parameterCount == 0) return@newProxyInstance "CrossingCount($real)"
            }
            if (counting) counts.getValue(counted(method.name)).increment()
            try {
                method.invoke(real, *(args ?: emptyArray()))
            } catch (thrown: InvocationTargetException) {
                throw thrown.targetException
            }
        } as QuicheApi

    fun start() {
        counts.values.forEach { it.reset() }
        counting = true
    }

    fun stop() {
        counting = false
    }

    /** The calls counted per function, most first. */
    fun byFunction(): List<Pair<String, Long>> =
        counts.map { (name, n) -> name to n.sum() }.filter { it.second > 0 }.sortedByDescending { it.second }

    /** A function's name as it is written: the compiled one of a call that takes value classes ends in a hash. */
    private fun counted(compiled: String): String = compiled.substringBefore('-')

    fun total(): Long = counts.values.sumOf { it.sum() }

    /** The calls to the functions in [names]. */
    fun of(names: Set<String>): Long = counts.filterKeys { it in names }.values.sumOf { it.sum() }

    /** The breakdown per [per] operations, as a table. */
    fun report(per: Int): String =
        byFunction().joinToString("\n", prefix = "  %6.2f total\n".format(total().toDouble() / per)) { (name, n) ->
            "  %6.2f %s".format(n.toDouble() / per, name)
        }
}
