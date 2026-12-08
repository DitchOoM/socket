@file:OptIn(InternalSocketLoopApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.IoTuning
import com.ditchoom.socket.LinuxLink
import com.ditchoom.socket.LinuxWrites
import com.ditchoom.socket.ReadBufferSource
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.ScopedSends
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.WriteShutdown
import com.ditchoom.socket.getLocalPort
import com.ditchoom.socket.getRemotePort
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.io.WriteRoute
import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.edge.PollRefused
import com.ditchoom.socket.mapErrnoToException
import com.ditchoom.socket.nio.seat.ChunkSource
import com.ditchoom.socket.nio.seat.PlainChunks
import com.ditchoom.socket.nio.seat.TcpSeat
import com.ditchoom.socket.translateRead
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Where a socket stands: not connected yet, connected, or closed for good. */
internal sealed interface LinkState {
    data object Unconnected : LinkState

    class Up(
        val link: EpollLink,
    ) : LinkState

    /** Closed with [link] up: buffers it lent still go back to it. */
    class Down(
        val link: EpollLink,
    ) : LinkState

    data object NeverUp : LinkState
}

/** A TCP connection on the shared owned loops, over epoll: the JVM's seat ([TcpSeat]) on a descriptor. */
internal abstract class EpollSocket(
    protected val config: TransportConfig,
    start: LinkState,
) : ClientSocket {
    private val state = AtomicReference<LinkState>(start)

    override val isOpen: Boolean
        get() =
            when (val now = state.load()) {
                is LinkState.Up -> now.link.channel.isOpen
                is LinkState.Down, LinkState.Unconnected, LinkState.NeverUp -> false
            }

    override val readPolicy: ReadPolicy get() = config.readPolicy

    override val writePolicy: WritePolicy get() = config.writePolicy

    override suspend fun localPort(): Int = portOr(::getLocalPort)

    override suspend fun remotePort(): Int = portOr(::getRemotePort)

    private fun portOr(port: (Int) -> Int): Int =
        when (val now = state.load()) {
            is LinkState.Up -> now.link.channel.useOr(NO_PORT, port)
            is LinkState.Down, LinkState.Unconnected, LinkState.NeverUp -> NO_PORT
        }

    /** The connection is up on [link], unless the socket was closed meanwhile: then [link] closes too, and this throws. */
    protected fun connected(link: EpollLink) {
        if (state.compareAndSet(LinkState.Unconnected, LinkState.Up(link))) return
        link.close()
        throw SocketClosedException.General("Socket closed before its connection completed")
    }

    private fun link(): EpollLink =
        when (val now = state.load()) {
            is LinkState.Up -> if (now.link.channel.isOpen) now.link else throw SocketClosedException.General("Socket is closed.")
            is LinkState.Down, LinkState.Unconnected, LinkState.NeverUp -> throw SocketClosedException.General("Socket is closed.")
        }

    final override val scopedReads = ScopedReads(Chunks())

    final override val scopedSends = ScopedSends(Writes(), scopedReads)

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun read(deadline: Duration): ReadResult = scopedReads.owned { translateRead { link().read(deadline) } }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten = BytesWritten(link().write(buffer, deadline))

    /** Scoped reads' bytes: the seat's own buffers, lent, or what TLS decrypted. */
    private inner class Chunks : ChunkReads {
        override fun now(): Any =
            when (val now = state.load()) {
                is LinkState.Up -> if (now.link.channel.isOpen) now.link.readNow() else NotNow
                is LinkState.Down, LinkState.Unconnected, LinkState.NeverUp -> NotNow
            }

        override suspend fun next(deadline: Duration): ReadResult = translateRead { link().readLent(deadline) }

        override fun giveBack(bytes: ReadBuffer) {
            val lender =
                when (val now = state.load()) {
                    is LinkState.Up -> now.link
                    is LinkState.Down -> now.link
                    LinkState.Unconnected, LinkState.NeverUp -> return bytes.freeIfNeeded()
                }
            if (bytes is PlatformBuffer) lender.giveBack(bytes) else bytes.freeIfNeeded()
        }
    }

    /** Scoped sends: straight to the seat's writer when the link is free, else as any write. */
    private inner class Writes : WriteRoute {
        private val inOrder = LinuxWrites(this@EpollSocket::write) { if (link() is TlsLink) LinuxLink.Tls else LinuxLink.Plain }

        override fun now(bytes: ReadBuffer): Any =
            when (val now = state.load()) {
                is LinkState.Up -> if (now.link.channel.isOpen) now.link.writeNow(bytes) else NotNow
                is LinkState.Down, LinkState.Unconnected, LinkState.NeverUp -> NotNow
            }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = inOrder.write(bytes, deadline)
    }

    /** Ends our direction after every byte written; reads go on. */
    suspend fun shutdownWrite(): WriteShutdown {
        link().shutdownWrite()
        return WriteShutdown.Sent
    }

    override suspend fun close() {
        scopedReads.close()
        closeLink()
    }

    protected fun closeLink() {
        while (true) {
            val now = state.load()
            when (now) {
                is LinkState.Up -> if (state.compareAndSet(now, LinkState.Down(now.link))) return now.link.close()
                LinkState.Unconnected -> if (state.compareAndSet(now, LinkState.NeverUp)) return
                is LinkState.Down, LinkState.NeverUp -> return
            }
        }
    }

    private companion object {
        const val NO_PORT = -1
    }
}

/** The server side of an accepted connection, seated on [loop]. It speaks no TLS, whatever [config] says. */
internal class EpollAcceptedSocket(
    fd: Int,
    loop: ChannelLoop,
    config: TransportConfig,
) : EpollSocket(config, LinkState.Up(plainLink(EpollChannel(fd), loop, config)))

internal fun plainLink(
    channel: EpollChannel,
    loop: ChannelLoop,
    config: TransportConfig,
): PlainLink = PlainLink(channel, TcpSeat(channel, loop, plainChunks(config)))

/**
 * Where a plain seat's reads take their buffers. With the default factory and read size every seat shares one pool, so
 * read memory follows the connections reading, not the connections open.
 */
internal fun plainChunks(config: TransportConfig): ChunkSource =
    PlainChunks(
        if (readsAsDefault(config)) sharedSeatReads else ReadBufferSource(config),
        config.io.readBufferSize,
    )

private fun readsAsDefault(config: TransportConfig): Boolean =
    config.bufferFactory === BufferFactory.Default && config.io.readBufferSize == IoTuning().readBufferSize

/** The next shared loop; one this process has no descriptors left to make is refused as any socket would be. */
internal fun nextLoop(): ChannelLoop =
    try {
        TcpSeat.loops.next()
    } catch (e: PollRefused) {
        throw mapErrnoToException(e.errno, "epoll")
    }

private val sharedSeatReads: ReadBufferSource by lazy { ReadBufferSource(TransportConfig()) }
