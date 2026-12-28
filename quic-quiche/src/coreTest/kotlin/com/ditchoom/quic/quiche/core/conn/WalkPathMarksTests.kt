package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.PathMark
import com.ditchoom.testkit.walk.WalkPath
import com.ditchoom.trace.TraceEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** Every token a connection's flight writes as a [TraceEvent.PathState] is one a walk's [WalkPath] names. */
class WalkPathMarksTests {
    @Test
    fun everyPathMarkAndNetworkChangeIsNamedByTheWalksReading() {
        val tokens = PathMark.entries.map { it.name } + NetworkChange.entries.map { it.name }
        val unknown = tokens.filter { WalkPath.of(TraceEvent.PathState(Duration.ZERO, it, LocalAddress.Unknown)) is WalkPath.Unknown }
        assertEquals(emptyList(), unknown, "marks the walk's reading does not name, so cannot tell open, end or unrelated")
    }
}
