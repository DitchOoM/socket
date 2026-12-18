@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.testkit.flight

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

internal actual fun installCoroutineProbes() = Unit

internal actual fun dumpCoroutines(): CoroutineDump = CoroutineDump.Unavailable("native", "DebugProbes is JVM only")

internal actual fun startResumeTrail(events: Int): ResumeTrail = NoTrail("thread context elements are JVM only")

internal actual fun dumpHeap(
    stem: String,
    directory: String,
): HeapDump = HeapDump.NotTaken("heap dumps are taken on Android devices only")

internal actual fun dumpThreads(): ThreadsDump = ThreadsDump.Unavailable("Kotlin/Native lists no other thread's stack")

/** `CORE_FLIGHT_STALL` seconds, under the `CORE_COROUTINES_DUMP` switch. */
internal actual fun stallBound(): StallBound = stallBoundOf(nativeSetting("CORE_COROUTINES_DUMP"), nativeSetting("CORE_FLIGHT_STALL"))

private fun nativeSetting(name: String): String = getenv(name)?.toKString().orEmpty()

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun takeLateStacks(late: com.ditchoom.io.LateLoop): LateStacks =
    LateStacks.Unavailable("Kotlin/Native lists no other thread's stack")

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun startLateLoopWatch(report: com.ditchoom.io.LateLoopSink) = Unit
