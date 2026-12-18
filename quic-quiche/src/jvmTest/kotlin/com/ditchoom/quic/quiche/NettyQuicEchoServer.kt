package com.ditchoom.quic.quiche

import io.netty.bootstrap.Bootstrap
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.EventLoopGroup
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.handler.codec.quic.InsecureQuicTokenHandler
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicConnectionPathStats
import io.netty.handler.codec.quic.QuicConnectionStats
import io.netty.handler.codec.quic.QuicPathEvent
import io.netty.handler.codec.quic.QuicServerCodecBuilder
import io.netty.handler.codec.quic.QuicSslContextBuilder
import io.netty.handler.codec.quic.QuicStreamChannel
import java.io.File
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * A QUIC echo server this library did not write: Netty's QUIC codec on `127.0.0.1`, with active migration
 * permitted. Every stream echoes what it reads. It records the path events Netty reports and the
 * connections it accepted, so a test can ask what the server saw of a client's migration.
 */
internal class NettyQuicEchoServer(
    certChain: File,
    privateKey: File,
    alpn: String,
    connectionIdLimit: Long,
) : AutoCloseable {
    private val group: EventLoopGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private val pathEvents = ConcurrentLinkedQueue<QuicPathEvent>()
    private val connections = ConcurrentLinkedQueue<QuicChannel>()
    private val timedEvents = ConcurrentLinkedQueue<Pair<Long, String>>()
    private val datagrams: Channel

    init {
        val codec =
            QuicServerCodecBuilder()
                .sslContext(QuicSslContextBuilder.forServer(privateKey, null, certChain).applicationProtocols(alpn).build())
                .maxIdleTimeout(IDLE_SECONDS, TimeUnit.SECONDS)
                .initialMaxData(CONNECTION_WINDOW)
                .initialMaxStreamDataBidirectionalLocal(STREAM_WINDOW)
                .initialMaxStreamDataBidirectionalRemote(STREAM_WINDOW)
                .initialMaxStreamsBidirectional(MAX_STREAMS)
                .activeMigration(true)
                .activeConnectionIdLimit(connectionIdLimit)
                .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                .handler(
                    object : ChannelInitializer<QuicChannel>() {
                        override fun initChannel(ch: QuicChannel) {
                            connections.add(ch)
                            ch.pipeline().addLast(PathEventRecorder(pathEvents, timedEvents))
                        }
                    },
                ).streamHandler(
                    object : ChannelInitializer<QuicStreamChannel>() {
                        override fun initChannel(ch: QuicStreamChannel) {
                            ch.pipeline().addLast(Echo())
                        }
                    },
                ).build()
        datagrams =
            try {
                Bootstrap()
                    .group(group)
                    .channel(NioDatagramChannel::class.java)
                    .handler(codec)
                    .bind(InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel()
            } catch (failed: Throwable) {
                stopThreads()
                throw failed
            }
    }

    val port: Int get() = (datagrams.localAddress() as InetSocketAddress).port

    /** The path events Netty has reported so far, oldest first. */
    fun pathEvents(): List<QuicPathEvent> = pathEvents.toList()

    /**
     * What Netty's quiche says of each connection and each of its paths now (the paths' address, validation state, loss,
     * round-trip time, window and bytes), and every path event it reported with its time in milliseconds after [origin] (a
     * [System.nanoTime] reading). Asked of the connection's own event loop, each answer waited for [STATS_WAIT_MILLIS].
     */
    fun report(
        origin: Long,
        withEvents: Boolean = true,
    ): String {
        val text = StringBuilder()
        for ((n, channel) in connections.withIndex()) {
            text.append("connection $n peer ${NettyPeer.of(channel.remoteSocketAddress())} active ${channel.isActive}\n")
            val whole = answer { channel.collectStats() }
            var paths = 0
            if (whole is QuicConnectionStats) {
                paths = whole.pathsCount().toInt()
                text.append(
                    "  connection: recv ${whole.recv()} sent ${whole.sent()} lost ${whole.lost()} retrans ${whole.retrans()} " +
                        "sentBytes ${whole.sentBytes()} recvBytes ${whole.recvBytes()} lostBytes ${whole.lostBytes()} " +
                        "streamRetransBytes ${whole.streamRetransBytes()} paths ${whole.pathsCount()}\n",
                )
            } else {
                text.append("  connection: $whole\n")
            }
            for (index in 0 until paths) {
                val path = answer { channel.collectPathStats(index) }
                if (path is QuicConnectionPathStats) {
                    val state = validationName(path.validationState())
                    text.append(
                        "  path $index: ${path.localAddress()} <-> ${path.peerAddress()} validation $state " +
                            "active ${path.active()} recv ${path.recv()} sent ${path.sent()} lost ${path.lost()} " +
                            "retrans ${path.retrans()} rtt ${path.rtt() / 1_000_000.0} ms cwnd ${path.cwnd()} " +
                            "sentBytes ${path.sentBytes()} recvBytes ${path.recvBytes()} lostBytes ${path.lostBytes()} " +
                            "pmtu ${path.pmtu()} deliveryRate ${path.deliveryRate()}\n",
                    )
                } else {
                    text.append("  path $index: $path\n")
                }
            }
        }
        if (withEvents) for ((at, event) in timedEvents) text.append("+%.3f ms path event %s\n".format((at - origin) / 1_000_000.0, event))
        return text.toString()
    }

    /** What the kernel says of Netty's own UDP socket: whether it dropped datagrams for a full receive queue. */
    fun socketReport(): String = UdpSocketDrops.of(port)

    /** quiche's names for a path's validation state (`quiche_path_stats.validation_state`). */
    private fun validationName(state: Long): String =
        when (state) {
            -1L -> "failed(-1)"
            0L -> "unknown(0)"
            1L -> "validating(1)"
            2L -> "validating-mtu(2)"
            3L -> "validated(3)"
            else -> "$state"
        }

    /** What [ask] answers within [STATS_WAIT_MILLIS], or a sentence saying it did not. */
    private fun answer(ask: () -> io.netty.util.concurrent.Future<*>): Any =
        try {
            val future = ask()
            if (future.await(STATS_WAIT_MILLIS, TimeUnit.MILLISECONDS) && future.isSuccess) {
                future.now
            } else {
                "no answer: ${future.cause() ?: "waited $STATS_WAIT_MILLIS ms"}"
            }
        } catch (failed: Throwable) {
            "no answer: $failed"
        }

    /** The peer Netty currently names for each connection it accepted. */
    fun peers(): List<NettyPeer> = connections.map { NettyPeer.of(it.remoteSocketAddress()) }

    /** Closes the socket and ends every thread the server started, whatever the close of the socket did. */
    override fun close() {
        try {
            datagrams.close().sync()
        } finally {
            stopThreads()
        }
    }

    private fun stopThreads() {
        group.shutdownGracefully(0, SHUTDOWN_SECONDS, TimeUnit.SECONDS).sync()
    }

    /** What Netty names as a connection's peer. */
    sealed interface NettyPeer {
        data class At(
            val port: Int,
        ) : NettyPeer

        /** The connection has no peer address any more (it closed), or one that is not an IP address. */
        data class NotAnIpPeer(
            val address: String,
        ) : NettyPeer

        companion object {
            fun of(address: SocketAddress?): NettyPeer =
                when (address) {
                    is InetSocketAddress -> At(address.port)
                    else -> NotAnIpPeer(address.toString())
                }
        }
    }

    private class PathEventRecorder(
        private val events: ConcurrentLinkedQueue<QuicPathEvent>,
        private val timed: ConcurrentLinkedQueue<Pair<Long, String>>,
    ) : ChannelInboundHandlerAdapter() {
        override fun userEventTriggered(
            ctx: ChannelHandlerContext,
            evt: Any,
        ) {
            if (evt is QuicPathEvent) {
                timed.add(System.nanoTime() to evt.toString())
                events.add(evt)
            }
            ctx.fireUserEventTriggered(evt)
        }
    }

    private class Echo : ChannelInboundHandlerAdapter() {
        override fun channelRead(
            ctx: ChannelHandlerContext,
            msg: Any,
        ) {
            ctx.write(msg)
        }

        override fun channelReadComplete(ctx: ChannelHandlerContext) {
            ctx.flush()
        }
    }

    private companion object {
        const val STATS_WAIT_MILLIS = 500L
        const val IDLE_SECONDS = 60L
        const val SHUTDOWN_SECONDS = 2L
        const val CONNECTION_WINDOW = 16L * 1024 * 1024
        const val STREAM_WINDOW = 1024L * 1024
        const val MAX_STREAMS = 16L
    }
}
