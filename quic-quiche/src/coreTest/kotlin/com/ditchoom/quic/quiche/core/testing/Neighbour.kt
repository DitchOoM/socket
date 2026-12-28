package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.SocketRefs
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.trace.TraceCapture
import kotlinx.coroutines.Runnable

/** A second client connection on [rig]'s loop. */
internal class Neighbour(
    rig: ConnRig,
) {
    val sink = RecordingSink()
    private val io = FakeIo()
    private val socket =
        SendPort(io, rig.loop.port, CallerLanes.None, RecordingWork(), rig.loop.counts, rig.loop.callerCounts)
    val conn =
        testConn(
            StubQuicheApi(),
            CoreTestRules,
            SendTarget.ConnectedPeer,
            TraceCapture.Off,
            rig.loop,
            socket,
            rig.clock,
            sink,
            ConnCounts(),
        )

    init {
        val endpoint =
            Endpoint(
                SocketRefs(notPolledRef()) { notPolledRef() },
                io,
                socket,
                Route.Fixed(
                    conn,
                    OwnBatch(SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))),
                    unreadCarried(),
                    unwatchedRest(rig.loop),
                ),
                Runnable { },
            )
        rig.loop.attach(endpoint)
        conn.start()
    }
}
