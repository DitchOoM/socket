package com.ditchoom.socket.testkit.flight

internal actual fun readKernelCounters(): KernelCounters = KernelCounters.Unread("Kotlin/JS test runs do not read the kernel's counters")

internal actual fun offTestThread(task: () -> Unit) = task()

internal actual fun concurrentContext(): String = "Kotlin/JS: other processes are not listed here"
