package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.startLoopThread
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.pool.FixedPool
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.JdkBacked
import com.ditchoom.quic.quiche.core.udp.JdkBytes
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.NioOneByOne
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendView
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.transport.loop.SelectorPoller
import com.ditchoom.transport.loop.SocketRef
import kotlinx.coroutines.Runnable
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel

internal fun jdk(bytes: NativeBytes): JdkBytes =
    when (val backed = JdkBytes.of(bytes)) {
        is JdkBacked.Backed -> backed.bytes
        is JdkBacked.NotJdkBacked -> throw AssertionError("the network factory is JDK-backed")
    }

/**
 * A loop on its own thread over a real non-blocking socket, serving one connection whose quiche echoes every datagram
 * back to [client]: the whole receive, turn and send path, with a real selector and socket.
 */
internal class NioEcho(
    val server: DatagramChannel,
    client: InetSocketAddress,
    threadName: String,
) {
    private val limits = BatchLimits(maxDatagrams = 64, maxDatagramSize = 1500)
    private val receiveBuffers = List(limits.maxDatagrams) { ReceiveBuffer(it, nativeBytes(limits.maxDatagramSize)) }
    private val send = SendBatch(nativeBytes(limits.maxDatagrams * limits.maxDatagramSize), limits)
    val sink = RecordingSink()
    val loop =
        Loop(
            id = 2,
            name = threadName,
            poller = SelectorPoller(jdkStackOfThisRuntime().scan),
            clock = MonotonicClock,
            receive = ReceiveBatch(FixedPool(limits.maxDatagrams) { receiveBuffers[it] }, limits),
            freeOnStop = { },
        )
    private val io = NioOneByOne(server, listOf(SendView(send.storage, jdk(send.storage))), receiveBuffers.map { jdk(it.bytes) })
    private val socket = SendPort(io, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts)
    val conn: Conn =
        testConn(
            // quiche stamps its datagrams on the clock the loop reads, as libquiche does.
            EchoQuiche(StubQuicheApi(MonotonicClock)),
            CoreTestRules,
            SendTarget.ServerReply(client.toPathKey(), ReplySource.Undecodable),
            TraceCapture.Off,
            loop,
            socket,
            MonotonicClock,
            sink,
            ConnCounts(),
        )
    val thread: Thread

    init {
        loop.place(
            Endpoint(
                SocketRefs(
                    SocketRef(server),
                    SocketRef(server),
                ),
                io,
                socket,
                Route.Fixed(conn, OwnBatch(send), unreadCarried()),
                Runnable {
                },
            ),
        )
        conn.start()
        thread = startLoopThread(loop, threadName)
    }
}
