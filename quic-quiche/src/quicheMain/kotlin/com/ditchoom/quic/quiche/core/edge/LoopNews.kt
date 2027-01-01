package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.StuckLoop
import com.ditchoom.quic.Quic
import com.ditchoom.quic.QuicLoopStuck
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell

/** The observer of this connection, [at], hears from now until its end that the loop it is on is stuck, when [watch] wants to. */
internal fun CoreConnection.hearsOfItsLoop(
    watch: Watch.On,
    at: Where.Link,
) {
    if (!watch.wants(Quic, Level.Problem)) return
    val hears = conn.loop.tell(LoopNews(watch, at))
    edge.closed.invokeOnCompletion { hears.stopped() }
}

/** That the connection's loop is stuck, told from outside the loop: what it says itself when it is back is its deadline's lateness. */
private class LoopNews(
    private val watch: Watch.On,
    private val at: Where.Link,
) : LateLoopSink {
    override fun late(report: LateLoop) = Unit

    override fun stuck(report: StuckLoop) = watch.tell(Quic, Level.Problem) { QuicLoopStuck(report, at) }
}
