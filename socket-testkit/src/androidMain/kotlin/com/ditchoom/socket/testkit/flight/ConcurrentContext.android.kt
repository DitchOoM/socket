package com.ditchoom.socket.testkit.flight

/** On a device the other processes are not listed: only this one's processors. */
internal actual fun concurrentContext(): String =
    "this process on a device: ${Runtime.getRuntime().availableProcessors()} processors; other processes are not listed here"
