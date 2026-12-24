package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import kotlin.jvm.JvmInline

/**
 * When quiche's pacer wants a datagram on the wire (its send info's time), on the loop's clock: no earlier than when quiche wrote it, and later
 * by its pacer's hold. A type of its own, for a reading of the clock ([Nanos]) is what round trips are measured from and what a recording holds.
 */
@JvmInline
internal value class DepartsAt(
    val nanos: Long,
) {
    /** Nanoseconds from [reading] to the departure. */
    fun after(reading: Nanos): Long = nanos - reading.value
}
