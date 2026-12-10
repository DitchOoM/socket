package com.ditchoom.transport

/** This thread's uncaught-exception handler; the thread's group, the default, when none was set. */
internal actual fun uncaughtOnThisThread(failure: Throwable) {
    val thread = Thread.currentThread()
    thread.uncaughtExceptionHandler.uncaughtException(thread, failure)
}
