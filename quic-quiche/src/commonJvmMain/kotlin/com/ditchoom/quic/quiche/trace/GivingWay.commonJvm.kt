package com.ditchoom.quic.quiche.trace

/**
 * The lowest priority while [work] runs, and the thread's own after it: the thread is lent by a pool. Android and macOS go by it; HotSpot
 * on Linux does not unless the process is started with `-XX:ThreadPriorityPolicy=1`, and the thread is one like any other there.
 */
internal actual inline fun givingWay(work: () -> Unit) {
    val thread = Thread.currentThread()
    val own = thread.priority
    val name = thread.name
    thread.priority = Thread.MIN_PRIORITY
    thread.name = TRACE_THREAD
    try {
        work()
    } finally {
        thread.name = name
        thread.priority = own
    }
}
