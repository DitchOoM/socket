package com.ditchoom.quic.quiche.trace

/**
 * Runs [work] on this thread, named [TRACE_THREAD] meanwhile where the platform lets a pool's thread be named.
 *
 * At the priority the thread has, never a lower one: a garbage collection waits until every thread has stopped, so one that gets no turn on a
 * busy machine holds up the whole process. On Windows with one busy process a core, collections took 463 to 1,735 ms in place of 13.
 */
internal expect inline fun namedForTraces(work: () -> Unit)

/** The name of a pool's thread while it calls trace sinks, in a thread dump or a profile. */
internal const val TRACE_THREAD = "quic-trace"
