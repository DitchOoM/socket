package com.ditchoom.testkit.flight

/** Android lists no monitors: the plain stacks stand in. */
internal actual fun threadsWithLocks(): String? = null

internal actual fun ownPid(): Long? =
    android.os.Process
        .myPid()
        .toLong()

internal actual fun machineLoad(): String = "processors ${Runtime.getRuntime().availableProcessors()}, load not reported on this platform"
