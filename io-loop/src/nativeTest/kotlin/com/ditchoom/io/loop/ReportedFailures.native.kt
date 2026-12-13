package com.ditchoom.io.loop

/** A native failure is reported to the error stream, which a test cannot read back: the block runs and reports none. */
internal actual fun <T> withReportedFailures(block: () -> T): Pair<T, List<Throwable>> = block() to emptyList()
