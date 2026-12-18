package com.ditchoom.leakkit

import com.ditchoom.buffer.BufferFactory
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
}

/** This config, with the kit's tracked factory when the kit is on; unchanged otherwise. */
fun TransportConfig.leaked(): TransportConfig = LeakKitHooks.active?.wrap(this) ?: this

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
