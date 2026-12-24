package com.ditchoom.quic.quiche.trace

/** Runs [work] on this thread behind the loops' threads, where the platform lets a thread give way, and named [TRACE_THREAD] meanwhile. */
internal expect inline fun givingWay(work: () -> Unit)

/** The name of a pool's thread while it calls trace sinks, in a thread dump or a profile. */
internal const val TRACE_THREAD = "quic-trace"
