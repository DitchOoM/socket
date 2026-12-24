package com.ditchoom.quic.quiche.trace

import com.ditchoom.trace.TraceSink

/** [sink] as a key: the object it is, whatever its own `equals` and `hashCode` say. */
internal class SinkItself(
    private val sink: TraceSink,
) {
    override fun equals(other: Any?): Boolean = other is SinkItself && other.sink === sink

    override fun hashCode(): Int = identityOf(sink)
}

/** The platform's own hash code of [any]. */
internal expect fun identityOf(any: Any): Int
