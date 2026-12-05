package com.ditchoom.socket.testkit.flight

internal actual fun readKernelCounters(): KernelCounters = KernelCounters.Unread(Unreadable.NotOnThisRuntime("Kotlin/JS"))

internal actual fun offTestThread(task: () -> Unit) = task()

internal actual fun concurrentContext(): String = "Kotlin/JS: other processes are not listed here"
