package com.ditchoom.testkit.flight

/** Android has no `java.lang.management`, and names no monitor's holder to an app. */
internal actual fun loopThreads(betweenReads: () -> Unit): LoopThreads = PlainLoopThreads()
