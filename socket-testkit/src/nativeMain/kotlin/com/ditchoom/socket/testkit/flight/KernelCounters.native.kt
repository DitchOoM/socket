package com.ditchoom.socket.testkit.flight

internal actual fun readKernelCounters(): KernelCounters =
    KernelCounters.Unread("Kotlin/Native test runs do not read the kernel's counters")

internal actual fun offTestThread(task: () -> Unit) = task()

internal actual fun concurrentContext(): String = "Kotlin/Native: other processes are not listed here"
