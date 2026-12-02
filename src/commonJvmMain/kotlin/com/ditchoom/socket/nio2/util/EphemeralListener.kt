package com.ditchoom.socket.nio2.util

import com.ditchoom.socket.SocketException
import com.ditchoom.socket.SocketIOException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.NetworkChannel
import java.nio.channels.ServerSocketChannel
import kotlin.time.Duration.Companion.milliseconds

private const val MAX_EPHEMERAL_ATTEMPTS = 16
private val LOOPBACK_PROOF_TIMEOUT = 500.milliseconds

/** Whether a connection to a listener's port on IPv4 loopback reaches that listener. */
internal sealed interface LoopbackReach {
    /** The connection was queued on the listener. */
    data object Reaches : LoopbackReach

    /** The connection completed, but another socket owns that port on IPv4 and took it. */
    data object Intercepted : LoopbackReach

    /** No connection could be made to prove either way, as on a host without IPv4 loopback. */
    data object Unverifiable : LoopbackReach
}

/**
 * Binds a listener on every interface at an ephemeral port that IPv4 loopback clients actually reach.
 *
 * On Darwin a dual-stack wildcard listener does not own the IPv4 half of its port. The OS draws the port
 * from the IPv6 table, so it can hand out a port another process already holds on `127.0.0.1` or
 * `0.0.0.0`; the bind succeeds and every IPv4 connection then completes against the other socket while
 * this listener stays silent. So each candidate is proven by connecting to it over IPv4 loopback and
 * accepting that connection; a candidate that is [LoopbackReach.Intercepted] is closed and another is
 * drawn. The proof connection is consumed here and never reaches the caller. Other platforms refuse such
 * a bind themselves, so there the proof always succeeds at once.
 *
 * [bind] opens one candidate and [dial] names the address the proof connects to; both are parameters so a
 * test can stand a stranger in front of a candidate.
 *
 * Closing a refused candidate is a blocking close, so call this off the caller's thread (as
 * `AsyncServerSocket.bind` does, inside `offTheAndroidMainThread`). A cancellation or timeout belonging to
 * the caller propagates and closes the candidate; only the proof's own bound is interpreted.
 *
 * @throws SocketIOException when [MAX_EPHEMERAL_ATTEMPTS] candidates were all intercepted.
 */
internal suspend fun bindEphemeralListener(
    backlog: Int,
    bind: () -> AsynchronousServerSocketChannel = { AsynchronousServerSocketChannel.open().bind(null, backlog) },
    dial: (AsynchronousServerSocketChannel) -> InetSocketAddress = ::loopbackAddressOf,
): AsynchronousServerSocketChannel {
    repeat(MAX_EPHEMERAL_ATTEMPTS) {
        val candidate = bind()
        val reach =
            try {
                candidate.loopbackReach(dial(candidate))
            } catch (e: Throwable) {
                // A cancelled caller must not be handed, or leak, a candidate.
                candidate.blockingClose()
                throw e
            }
        when (reach) {
            LoopbackReach.Reaches, LoopbackReach.Unverifiable -> return candidate
            LoopbackReach.Intercepted -> candidate.blockingClose()
        }
    }
    throw SocketIOException("No ephemeral port reachable over IPv4 loopback after $MAX_EPHEMERAL_ATTEMPTS draws")
}

internal suspend fun AsynchronousServerSocketChannel.loopbackReach(dial: InetSocketAddress): LoopbackReach {
    val client = asyncSocket()
    try {
        try {
            client.aConnect(dial, LOOPBACK_PROOF_TIMEOUT)
        } catch (e: SocketException) {
            return LoopbackReach.Unverifiable
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive() // a timeout that is the caller's propagates
            return LoopbackReach.Unverifiable
        }
        return try {
            withTimeout(LOOPBACK_PROOF_TIMEOUT) { aAccept() }.blockingClose()
            LoopbackReach.Reaches
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive() // a timeout that is the caller's propagates
            LoopbackReach.Intercepted
        }
    } finally {
        client.blockingClose()
    }
}

/**
 * Binds a blocking plain-NIO listener on every interface at an ephemeral port, for `SelectorServerSocket` and
 * `NioServerSocket`. [bind] opens one candidate and [dial] names the address a proof would connect to.
 */
internal suspend fun bindEphemeralServerChannel(
    backlog: Int,
    bind: () -> ServerSocketChannel = { openEphemeralServerChannel(backlog) },
    @Suppress("UNUSED_PARAMETER") dial: (ServerSocketChannel) -> InetSocketAddress = ::loopbackAddressOf,
): ServerSocketChannel = bind()

private fun openEphemeralServerChannel(backlog: Int): ServerSocketChannel {
    val channel = ServerSocketChannel.open()
    try {
        // socket().bind, not bind(): ServerSocketChannel.bind needs Android API 24.
        channel.socket().bind(null, backlog)
        return channel
    } catch (e: Throwable) {
        channel.blockingClose()
        throw e
    }
}

private fun loopbackAddressOf(listener: NetworkChannel) =
    InetSocketAddress(InetAddress.getByName("127.0.0.1"), (listener.localAddress as InetSocketAddress).port)
