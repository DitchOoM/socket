package com.ditchoom.testkit.flight

internal actual fun readKernelCounters(): KernelCounters = KernelCounters.Unread(Unreadable.NotOnThisRuntime("Kotlin/JS"))

internal actual fun offTestThread(task: () -> Unit) = task()

internal actual fun concurrentContext(): String = "Kotlin/JS: other processes are not listed here"

internal actual fun udpPortOwners(ports: Set<Int>): String = "Kotlin/JS: the owners of a port are not listed here"
