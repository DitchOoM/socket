package com.ditchoom.socket.testkit.flight

internal actual fun installCoroutineProbes() = Unit

internal actual fun dumpCoroutines(): CoroutineDump = CoroutineDump.Unavailable("wasmJs", "DebugProbes is JVM only")

internal actual fun startResumeTrail(): ResumeTrail = NoTrail("thread context elements are JVM only")
