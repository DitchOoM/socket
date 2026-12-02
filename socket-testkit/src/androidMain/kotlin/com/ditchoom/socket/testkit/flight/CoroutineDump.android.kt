package com.ditchoom.socket.testkit.flight

import androidx.test.platform.app.InstrumentationRegistry

internal actual fun installCoroutineProbes() = Unit

internal actual fun dumpCoroutines(): CoroutineDump = CoroutineDump.Unavailable("android", "DebugProbes needs a JVM agent")

/**
 * A ring when `core.coroutines.dump` is `on`: a host-side test's system property, else the instrumentation argument of
 * that name (an instrumented process inherits the device's environment, not the host's). The registry is `compileOnly`,
 * absent outside an instrumented run, and throws before the runner registered its arguments.
 */
internal actual fun startResumeTrail(): ResumeTrail =
    trailOf(
        System.getProperty(COROUTINE_DUMP).orEmpty().ifEmpty {
            runCatching { InstrumentationRegistry.getArguments().getString(COROUTINE_DUMP) }.getOrNull().orEmpty()
        },
    )

private const val COROUTINE_DUMP = "core.coroutines.dump"
