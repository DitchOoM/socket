package com.ditchoom.quic.quiche

/**
 * The poller calls about the poller itself, whose refusal nobody can act on but the loop's containment: it is thrown as a
 * [NativeSocketRefusal], as the JDK selector throws its `IOException`, and the loop ends its connections with it. One about a single
 * socket is an answer ([com.ditchoom.io.loop.PollerAnswer]).
 */
internal fun NetShim.checkedWait(
    poller: Long,
    mode: Int,
    nanos: Long,
): Int {
    val result = pollerWait(poller, mode, nanos)
    if (result < 0) throw NativeSocketRefusal(SocketRefusal.of(-result))
    return result
}

internal fun NetShim.checkedWake(poller: Long) = checked(pollerWake(poller))

private fun checked(result: Int) {
    if (result < 0) throw NativeSocketRefusal(SocketRefusal.of(-result))
}
