package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.time.LoopClock

/** A loop's clock that stands still, on every thread: for a test whose subject is not time, so no step in it is ever long. */
internal object StillClock : LoopClock {
    override fun now(): Nanos = Nanos(0L)
}
