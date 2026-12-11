package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Tier
import com.ditchoom.quic.quiche.core.life.Tiers
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.reportOnThisThread

/** A caller's thread threw inside: the connection ends with it, and what it cannot contain is reported. */
internal fun Turn.abandon(
    now: Nanos,
    thrown: Throwable,
) {
    when (Tiers.of(thrown)) {
        Tier.Connection -> fail(now, thrown)
        Tier.Process -> {
            finish(now, ConnEnd.CallerFailed(Thrown(thrown)))
            reportOnThisThread(thrown)
        }
    }
}
