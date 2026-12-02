package com.ditchoom.socket.testkit.flight

internal actual fun installCoroutineProbes() = Unit

internal actual fun dumpCoroutines(): CoroutineDump = CoroutineDump.Unavailable("android", "DebugProbes needs a JVM agent")
