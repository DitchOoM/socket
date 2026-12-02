package com.ditchoom.socket.testkit.flight

/** A failed test's heap dump, where the platform takes one. */
internal sealed interface HeapDump {
    class Written(
        val path: String,
    ) : HeapDump

    /** None was taken, for [reason]. */
    class NotTaken(
        val reason: String,
    ) : HeapDump
}

/** Dumps the heap to `<method>.hprof` in [directory] for the failed [test], when this platform and run take one. */
internal expect fun dumpHeap(
    test: TestName,
    directory: String,
): HeapDump
