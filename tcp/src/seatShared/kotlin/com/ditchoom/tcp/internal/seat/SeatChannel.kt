@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.OffThePoller
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.tcp.WhileDialing
import kotlin.time.Duration

/**
 * What a [TcpSeat] asks of its socket, at the level of the operations: try a read, try a gather write, finish a connect,
 * close. One implementation per target (NIO's `SocketChannel` on the JVM and Android); a loop that works by readiness
 * (epoll) or by completion (a ring) seats the same logic over its own. The operations that fail throw a
 * [com.ditchoom.transport.TransportException], never the OS's own exception type (and no `java.io.IOException`).
 */
internal interface SeatChannel :
    ChannelRead,
    Writev {
    /** What the seat's loop watches: the socket's channel or descriptor, read again whenever the loop seats it. */
    val socket: SocketRef

    /** Loop thread, after the loop saw the connect ready: whether it is complete. A failed connect throws, naming [dialing]. */
    fun finishConnect(dialing: WhileDialing): Boolean

    /** Any thread: the socket is closed now, its input and output shut first. Never throws. */
    fun closeNow()

    /**
     * Told once, when the seat's loop does not watch the socket any more or never did: a socket that is only a number is closed no
     * earlier than this, whoever asked. A channel that keeps its number until it left the loop itself does nothing. Never throws.
     */
    fun offTheLoop(proof: OffThePoller) = Unit

    /** Loop thread, before a write that waited for room goes on: the loop saw the socket writable. */
    fun roomSeen() = Unit

    /**
     * Loop thread: how long to wait before the loop is asked for room (or for bytes) again. [Duration.ZERO] but after a call that moved
     * nothing on a socket that said it is ready, or that the kernel had no memory for: nothing tells when that is over, and a loop that asked
     * at once would find the socket ready and spin.
     */
    val pauseBeforeWrite: Duration get() = Duration.ZERO
    val pauseBeforeRead: Duration get() = Duration.ZERO

    /** Loop thread: our direction ends with a FIN after what was written; reads go on. Never throws. */
    fun endOutput()

    /**
     * Loop thread: reads what has arrived and throws it away, into one buffer the loop's thread owns (so a connection holds none):
     * the bytes dropped (more than 0), 0 when nothing is there now, -1 at the peer's end. A failure throws.
     */
    fun discard(): Int

    /** Loop thread: the connection is reset (what is unsent is dropped, the peer sees an RST) and the socket closed. Never throws. */
    fun abortNow()

    /** What a caller sees of [failure] thrown while the seat used the socket (its own, or the loop's): never a raw OS exception. */
    fun failureOf(failure: Exception): Throwable
}

/** Starts a connect on the loop's behalf: whether it completed at once (a connect the kernel cannot finish waits for the loop). */
internal fun interface ConnectStart {
    fun start(): Boolean
}
