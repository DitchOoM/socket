package com.ditchoom.transport

/** The host's error stream, as an uncaught coroutine exception is reported there. */
internal actual fun uncaughtOnThisThread(failure: Throwable) = consoleError(failure.stackTraceToString())

private fun consoleError(message: String): Unit = js("console.error(message)")
