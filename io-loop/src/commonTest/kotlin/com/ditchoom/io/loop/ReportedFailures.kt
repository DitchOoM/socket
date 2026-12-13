package com.ditchoom.io.loop

/**
 * [block]'s result and the failures [reportOnThisThread] was handed meanwhile, where the platform lets a test read them
 * back (JVM and Android: the thread's uncaught-exception handler); empty where it cannot (native: the error stream).
 */
internal expect fun <T> withReportedFailures(block: () -> T): Pair<T, List<Throwable>>
