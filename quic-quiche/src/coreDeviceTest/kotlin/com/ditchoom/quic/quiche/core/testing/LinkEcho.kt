package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.edge.LinkedSocket
import com.ditchoom.quic.quiche.core.edge.io
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.startLoopThread
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.ready.NativePoller
import com.ditchoom.quic.quiche.core.ready.PollerOpened
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.link.ClientSockets
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.jdkLinks
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.quiche.toInetSocketAddress
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import kotlinx.coroutines.Runnable
import java.net.InetSocketAddress
import kotlin.test.assertIs

/** The stack an echo's loop runs on. */
internal enum class EchoStack { Native, Jdk }

/**
 * A loop on its own thread over a link of its stack's engine (qnet's on the native stack, the JDK's channels on the JDK stack) and
 * that stack's poller, serving one connection whose quiche echoes every datagram back to the client that sent the first one: the whole
 * receive, turn and send path, with a real poller and socket.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal class LinkEcho(
    private val threadName: String,
    stack: EchoStack,
    /** The clock quiche stamps its datagrams on: the loop's, as libquiche's. */
    private val stamp: LoopClock = MonotonicClock,
) {
    private val limits = BatchLimits(maxDatagrams = 64, maxDatagramSize = 1500)
    private val receiveBuffers = List(limits.maxDatagrams) { ReceiveBuffer(it, nativeBytes(limits.maxDatagramSize)) }
    private val send = SendBatch(nativeBytes(limits.maxDatagrams * limits.maxDatagramSize), limits)
    private val links: NativeLinks =
        when (stack) {
            EchoStack.Native -> nativeLinks(nativeStack(LinkEcho::class))
            EchoStack.Jdk -> jdkLinks(jdkStackOfThisRuntime())
        }
    private val poller: Poller =
        when (stack) {
            EchoStack.Native ->
                when (val opened = NativePoller.open(nativeShim(LinkEcho::class), 64)) {
                    is PollerOpened.Opened -> opened.poller
                    is PollerOpened.Refused -> throw AssertionError("qnet refused the poller: ${opened.refusal}")
                }
            EchoStack.Jdk -> SelectorPoller(jdkStackOfThisRuntime().scan)
        }
    private val opened =
        assertIs<Opened.Link>(
            links.engine.open(
                specOf(
                    InetSocketAddress("127.0.0.1", 0).toPathKey(),
                    SocketPeer.Unconnected,
                    SocketBuffers.Default,
                    ClientSockets.ConnectedToPeer,
                ),
            ),
        )

    /** Where the echo listens. */
    val address: InetSocketAddress = opened.local.toPathKey().toInetSocketAddress() ?: throw AssertionError("no local address")
    val sink = RecordingSink()
    private val io =
        LinkedSocket(opened, links, SocketPeer.Unconnected, SocketBuffers.Default, UdpBatching.Newest, links.clients)
            .io(
                ReceiveSlab(nativeBytes(limits.maxDatagrams * limits.maxDatagramSize), limits.maxDatagrams, limits.maxDatagramSize),
                LinkLedger(),
            ) { }
    val loop =
        Loop(
            id = 3,
            name = threadName,
            poller = poller,
            clock = MonotonicClock,
            receive = ReceiveBatch(FixedPool(limits.maxDatagrams) { receiveBuffers[it] }, limits),
            freeOnStop = { },
        )
    private val sendPort = SendPort(io, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts)
    lateinit var conn: Conn
        private set
    lateinit var thread: Thread
        private set

    /** The descriptor the native poller watches; only on the native stack. */
    val descriptor: Int
        get() = (opened.link.waits as com.ditchoom.io.datagram.LinkWaits.Readiness).fd

    /** Starts serving one connection that echoes to [client]. */
    fun start(client: InetSocketAddress): LinkEcho {
        conn =
            testConn(
                // quiche stamps its datagrams on the clock the loop reads, as libquiche does.
                EchoQuiche(StubQuicheApi(stamp)),
                CoreTestRules,
                SendTarget.ServerReply(client.toPathKey(), ReplySource.Undecodable),
                TraceCapture.Off,
                loop,
                sendPort,
                MonotonicClock,
                sink,
                ConnCounts(),
            )
        loop.place(
            Endpoint(
                SocketRefs(links.watch { io.carryingWaits() }, links.watch { io.secondWaits() }),
                io,
                sendPort,
                Route.Fixed(conn, OwnBatch(send), unreadCarried(), unwatchedRest(loop)),
                Runnable { },
            ),
        )
        conn.start()
        thread = startLoopThread(loop, threadName)
        return this
    }
}
