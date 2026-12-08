@file:OptIn(InternalSocketLoopApi::class, ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.closeSocket
import com.ditchoom.socket.handOff
import com.ditchoom.socket.listenOn
import com.ditchoom.socket.listenerSocket
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.Ops
import com.ditchoom.socket.loop.Readiness
import com.ditchoom.socket.loop.edge.ReadinessSeat
import com.ditchoom.socket.mapErrnoToException
import com.ditchoom.socket.setNonBlocking
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.EINVAL
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.accept
import platform.posix.errno
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A listener on a shared owned loop, over epoll: each accepted connection is seated on the next loop. */
internal class EpollServerSocket(
    private val config: TransportConfig,
) : ServerSocket {
    private sealed interface State {
        data object Unbound : State

        class Listening(
            val channel: EpollChannel,
            val seat: ReadinessSeat,
            val port: Int,
        ) : State {
            /** The seat takes one waiter at a time; the flow may be collected more than once. */
            val accepting = Mutex()
        }

        data object Closed : State
    }

    private val state = AtomicReference<State>(State.Unbound)

    override suspend fun bind(
        port: Int,
        host: String?,
        backlog: Int,
    ): Flow<ClientSocket> {
        val loop = nextLoop()
        val fd = listenerSocket(host)
        val channel = EpollChannel(fd)
        val bound =
            try {
                listenOn(fd, port, host, backlog)
            } catch (e: Exception) {
                channel.closeNow()
                throw e
            }
        val seat = ReadinessSeat(channel.socket, Ops.ACCEPT, loop) { channel.closeNow() }
        val listening = State.Listening(channel, seat, bound)
        if (!state.compareAndSet(State.Unbound, listening)) {
            channel.closeNow()
            throw SocketClosedException.General("The server socket is bound or closed already")
        }
        return flow {
            while (true) {
                when (val next = next(listening)) {
                    is Next.Accepted -> handOff(next.socket)
                    Next.Ended -> return@flow
                }
            }
        }
    }

    private sealed interface Next {
        class Accepted(
            val socket: ClientSocket,
        ) : Next

        /** The listener closed. */
        data object Ended : Next
    }

    private suspend fun next(listening: State.Listening): Next {
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val fd = listening.channel.useOr(-EBADF, ::acceptOn)) {
                -EBADF, -EINVAL -> return Next.Ended
                -EAGAIN ->
                    when (listening.accepting.withLock { listening.seat.awaitIncoming() }) {
                        Readiness.Ready -> Unit
                        Readiness.Closed -> return Next.Ended
                    }
                // No descriptor for the connection: named, not tried again at once.
                -EMFILE, -ENFILE -> throw mapErrnoToException(-fd, "accept")
                // A connection that failed before it was accepted (accept(2)): the next one is asked for.
                else -> if (fd >= 0) return Next.Accepted(accepted(fd))
            }
        }
    }

    private fun accepted(fd: Int): ClientSocket {
        try {
            setNonBlocking(fd)
            return EpollAcceptedSocket(fd, nextLoop(), config)
        } catch (e: SocketException) {
            closeSocket(fd)
            throw e
        }
    }

    /** The accepted descriptor, or the errno, negated. */
    private fun acceptOn(listener: Int): Int {
        val fd = accept(listener, null, null)
        return if (fd >= 0) fd else -errno
    }

    override fun isListening(): Boolean =
        when (val now = state.load()) {
            is State.Listening -> now.channel.isOpen
            State.Unbound, State.Closed -> false
        }

    override fun port(): Int =
        when (val now = state.load()) {
            is State.Listening -> now.port
            State.Unbound, State.Closed -> -1
        }

    /** Stops listening and ends a pending accept; the last one out closes the descriptor. */
    override suspend fun close() {
        when (val was = state.exchange(State.Closed)) {
            is State.Listening -> {
                was.seat.close()
                was.channel.closeNow()
            }
            State.Unbound, State.Closed -> Unit
        }
    }
}
