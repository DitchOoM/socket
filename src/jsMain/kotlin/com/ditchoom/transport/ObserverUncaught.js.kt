package com.ditchoom.transport

/** Node's error stream, as an uncaught coroutine exception is reported there. */
internal actual fun uncaughtOnThisThread(failure: Throwable) {
    console.error(failure)
}
