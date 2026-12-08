package com.ditchoom.socket.quic.core.observe

import android.os.Looper

/** What this process runs on: an Android device, or a JVM running Android unit tests against the stub `android.jar`. */
internal sealed interface AndroidRuntime {
    /** A device, whose main looper runs on [mainThread]. */
    class Device(
        val mainThread: Thread,
    ) : AndroidRuntime

    /** The stub `android.jar`: its calls throw or answer defaults, so there is no main looper and no system trace. */
    data object StubJar : AndroidRuntime
}

/** This process's [AndroidRuntime], read once. */
internal val androidRuntime: AndroidRuntime = probedRuntime()

private fun probedRuntime(): AndroidRuntime =
    try {
        when (val thread = Looper.getMainLooper()?.thread) {
            null -> AndroidRuntime.StubJar
            else -> AndroidRuntime.Device(thread)
        }
    } catch (stub: RuntimeException) {
        AndroidRuntime.StubJar
    }
