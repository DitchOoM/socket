package com.ditchoom.testkit.flight

// Node has no blocking calls on its one thread; Kotlin/Native cannot read another thread's stack, so no loop is watched here yet.
internal actual fun beginLoopWatch(onFound: (BlockedOnLoop) -> Unit): LoopWatch = NoLoopWatch

internal actual fun loopGuardDefault(): Boolean = false
