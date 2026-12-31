package com.ditchoom.quic.quiche.trace

internal actual inline fun namedForTraces(work: () -> Unit) {
    val thread = Thread.currentThread()
    val name = thread.name
    thread.name = TRACE_THREAD
    try {
        work()
    } finally {
        thread.name = name
    }
}
