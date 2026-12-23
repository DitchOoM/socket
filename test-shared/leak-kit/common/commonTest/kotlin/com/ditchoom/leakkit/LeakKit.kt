package com.ditchoom.leakkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.testkit.FailureRing
import com.ditchoom.sansio.testkit.Ring
import com.ditchoom.transport.TransportConfig

/**
 * What the leak kit puts in place of a config's memory. Common code only knows this much: the kit itself (a tracked factory per
 * config, the JUnit listener that settles it when each test ends) is JVM-only and lives in `withKit/jvmTest`. The hook is set by
 * that listener when a JVM test task runs with the kit on; with no hook, [leaked] answers the config unchanged, which is every
 * other target, every task the kit is off for (allocation, speed, soak, malloc-check) and every local run without `-PleakKit`.
 */
interface LeakKitHook {
    /** The config, with its own tracked factory in place of the one it had. */
    fun wrap(config: TransportConfig): TransportConfig

    /** The memory a listener or a channel-lent connect is given: a tracked factory of its own. */
    fun memory(): BufferFactory
}

/** Where the JVM kit's listener puts its hook. */
object LeakKitHooks {
    @kotlin.concurrent.Volatile
    var active: LeakKitHook? = null

    /**
     * What a module's own fixtures give back when a test ends (a rig's connections, say): called by the listener before it settles
     * the test, so the give-back and the check are one order by construction and not two listeners racing.
     */
    @kotlin.concurrent.Volatile
    var fixturesGiveBack: (() -> Unit)? = null

    /**
     * Pool runs a module's library keeps on purpose and by a bound (QUIC's idle read bank, say), by name and count, read by the
     * listener when it decides what the shared pool grew by that no tracked factory holds: they are reported as such and are not UNSEEN, which fails the lane. Name only what a bound ends.
     */
    @kotlin.concurrent.Volatile
    var keptOnPurpose: (() -> Map<String, Int>)? = null
}

/**
 * This config, with the kit's tracked factory when the kit is on, and with the running test's failure ring ([evidenced]) when a
 * runner began one; unchanged otherwise.
 */
fun TransportConfig.leaked(): TransportConfig = (LeakKitHooks.active?.wrap(this) ?: this).evidenced()

/**
 * This config telling the running test's [FailureRing] what its connections do: the layers the runner named, kept in the ring and
 * written only if the test fails. Unchanged when no ring runs (a task that measures the production path, a target with no
 * runner listener) and when it joined already.
 */
@OptIn(ExperimentalSansIoApi::class)
fun TransportConfig.evidenced(): TransportConfig =
    when (val ring = FailureRing.now()) {
        is Ring.Off -> this
        is Ring.On ->
            if (observing.any { it is Observation.Kept && it.recorder === ring.recorder }) this else observe(ring.layers, ring.recorder)
    }

/** The memory a listener or a channel-lent connect is given in place of its default: a tracked factory when the kit is on, the default otherwise. */
fun leakedMemory(): BufferFactory = LeakKitHooks.active?.memory() ?: TransportConfig.Default.bufferFactory

/**
 * Told, by the kit's listener, of each LEAK or HELD it settles for a test, so the runner's other evidence (a passed test's flight
 * recordings, which its own listener would have deleted by then) can be kept for the test the kit names. [named] is called with the
 * JUnit unique id of the test and the finding's line; unset, the kit tells no one.
 */
object LeakVerdicts {
    @kotlin.concurrent.Volatile
    var named: ((testId: String, finding: String) -> Unit)? = null
}
