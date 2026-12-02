package com.ditchoom.socket.testkit.flight

import androidx.test.platform.app.InstrumentationRegistry

internal actual fun installCoroutineProbes() = Unit

internal actual fun dumpCoroutines(): CoroutineDump = CoroutineDump.Unavailable("android", "DebugProbes needs a JVM agent")

/** A ring when `core.coroutines.dump` is `on`. */
internal actual fun startResumeTrail(events: Int): ResumeTrail = trailOf(androidSetting(COROUTINE_DUMP), events)

/** `core.flight.stall` seconds, under the `core.coroutines.dump` switch. */
internal actual fun stallBound(): StallBound = stallBoundOf(androidSetting(COROUTINE_DUMP), androidSetting("core.flight.stall"))

/**
 * A host-side test's system property [name], else the instrumentation argument of that name (an instrumented process
 * inherits the device's environment, not the host's). The registry is `compileOnly`, absent outside an instrumented
 * run, and throws before the runner registered its arguments.
 */
private fun androidSetting(name: String): String =
    System.getProperty(name).orEmpty().ifEmpty {
        runCatching { InstrumentationRegistry.getArguments().getString(name) }.getOrNull().orEmpty()
    }

private const val COROUTINE_DUMP = "core.coroutines.dump"
