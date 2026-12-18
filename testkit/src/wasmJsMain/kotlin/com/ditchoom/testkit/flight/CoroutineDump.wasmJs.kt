package com.ditchoom.testkit.flight

internal actual fun installCoroutineProbes() = Unit

internal actual fun dumpCoroutines(): CoroutineDump = CoroutineDump.Unavailable("wasmJs", "DebugProbes is JVM only")

internal actual fun startResumeTrail(events: Int): ResumeTrail = NoTrail("thread context elements are JVM only")

internal actual fun dumpHeap(
    stem: String,
    directory: String,
): HeapDump = HeapDump.NotTaken("heap dumps are taken on Android devices only")

internal actual fun dumpThreads(): ThreadsDump = ThreadsDump.Unavailable("one thread")

/** One thread: a hung body holds it, so no watch of its own can run beside it. */
internal actual fun stallBound(): StallBound = StallBound.Off("one thread: no watch can run beside a hung body")

internal actual fun startStallTimer(): TimerStart = TimerStart.Unstarted("one thread")

internal actual fun pauseWatchThread(pause: kotlin.time.Duration) = Unit

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun takeLateStacks(late: com.ditchoom.io.LateLoop): LateStacks = LateStacks.Unavailable("one thread")

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun startLateLoopWatch(report: com.ditchoom.io.LateLoopSink) = Unit
