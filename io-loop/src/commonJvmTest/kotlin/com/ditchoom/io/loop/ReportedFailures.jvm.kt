package com.ditchoom.io.loop

/**
 * Runs [block] with this thread's uncaught-exception handler set to one that notes failures, so [reportOnThisThread] reaches
 * a handler that does not end the process: on Android the default handler kills it, which is what an unhandled failure
 * should do there and what a test of "the others still fire" must not meet.
 */
internal actual fun <T> withReportedFailures(block: () -> T): Pair<T, List<Throwable>> {
    val thread = Thread.currentThread()
    val before = thread.uncaughtExceptionHandler
    val noted = mutableListOf<Throwable>()
    thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> noted += failure }
    try {
        return block() to noted
    } finally {
        thread.uncaughtExceptionHandler = before
    }
}
