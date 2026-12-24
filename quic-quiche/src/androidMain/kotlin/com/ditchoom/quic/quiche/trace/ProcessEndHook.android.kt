package com.ditchoom.quic.quiche.trace

/** An uncaught exception ends an Android app's process. */
internal actual class ProcessEndHook actual constructor(
    handOn: suspend () -> Unit,
) {
    private val uncaught = UncaughtHook(handOn)

    actual fun set() = uncaught.set()
}
