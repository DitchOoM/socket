@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.SocketRef

/**
 * What a [TcpSeat] asks of its socket, at the level of the operations: try a read, try a gather write, finish a connect,
 * close. One implementation per target (NIO's `SocketChannel` on the JVM and Android); a loop that works by readiness
 * (epoll) or by completion (a ring) seats the same logic over its own. The operations that fail throw a
 * [com.ditchoom.transport.PlatformIOException], never the OS's own exception type.
 */
internal interface SeatChannel :
    ChannelRead,
    Writev {
    /** What the seat's loop watches: the socket's channel or descriptor, read again whenever the loop seats it. */
    val socket: SocketRef

    /** Loop thread, after the loop saw the connect ready: whether it is complete. A failed connect throws. */
    fun finishConnect(): Boolean

    /** Any thread: the socket is closed now, its input and output shut first. Never throws. */
    fun closeNow()

    /** Loop thread: the connection is reset (what is unsent is dropped, the peer sees an RST) and the socket closed. Never throws. */
    fun abortNow()

    /** What a caller sees of [failure] thrown while the seat used the socket (its own, or the loop's): never a raw OS exception. */
    fun failureOf(failure: Exception): Throwable
}

/** Starts a connect on the loop's behalf: whether it completed at once (a connect the kernel cannot finish waits for the loop). */
internal fun interface ConnectStart {
    fun start(): Boolean
}
