package com.ditchoom.testkit.flight

internal actual fun readKernelCounters(): KernelCounters = KernelCounters.Unread(Unreadable.NotOnThisRuntime("Kotlin/Native"))

internal actual fun offTestThread(task: () -> Unit) = task()

internal actual fun concurrentContext(): String = "Kotlin/Native: other processes are not listed here"

internal actual fun udpPortOwners(ports: Set<Int>): String = "Kotlin/Native: the owners of a port are not listed here"
