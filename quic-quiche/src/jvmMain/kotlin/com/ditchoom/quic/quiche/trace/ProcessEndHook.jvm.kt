package com.ditchoom.quic.quiche.trace

import kotlinx.coroutines.runBlocking

/** A thread's uncaught exception does not end a JVM: its end is its shutdown, whatever began it but a kill or a native fault. */
internal actual class ProcessEndHook actual constructor(
    handOn: suspend () -> Unit,
) {
    private val hook = Thread({ runBlocking { handOn() } }, "quic-trace-end")

    actual fun set() =
        try {
            Runtime.getRuntime().addShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // A process that is ending already takes no hook any more.
            Unit
        }
}
