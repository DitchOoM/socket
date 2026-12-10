package com.ditchoom.transport.loop

import kotlinx.coroutines.Runnable

/*
 * What a ChannelLoop asks of its OS, one actual per target: NIO's selector on the JVM and Android (commonJvmMain), epoll on
 * Linux (linuxMain). The seam is at the operation level (seat a socket, set its interest, wait, wake), so a poller that
 * works by readiness (epoll, kqueue) and one that works by completion (a ring) both fit behind it. Each actual is a final
 * class, so the loop's calls into it are direct, as they were when the loop held a selector.
 */

/** Interest and readiness bits of a seated socket: the values of `java.nio.channels.SelectionKey`'s ops, so the JVM passes them through. */
@InternalSocketLoopApi
object Ops {
    const val READ = 1
    const val WRITE = 4
    const val CONNECT = 8
    const val ACCEPT = 16
}

/** A socket's registration with a [SeatPoller]: its interest, and whether the OS still has it. Loop thread only. */
@InternalSocketLoopApi
expect class SeatKey {
    /** False once the socket was closed or unseated: nothing will be ready again. */
    val isValid: Boolean

    /** The [Ops] the poller watches the socket for. */
    var interest: Int
}

/**
 * The poller of a [ChannelLoop]: [Poller] for the wait and the wake, and a socket's seat for the readiness of the TCP and
 * UDP channels that are seated on the loop with interest of their own.
 */
@InternalSocketLoopApi
expect class SeatPoller : Poller {
    /** Seats [socket] for [ops], reported as [token]; a socket the OS refuses (closed) takes no token. */
    fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey

    /** Ends [key]'s seat and returns the token it was reported as; the OS lets go of the socket by the next wait. */
    fun unseat(key: SeatKey): Int

    // The Poller's calls, repeated: an expect class does not inherit what it has not declared.
    override fun add(
        socket: SocketRef,
        token: Int,
    )

    override fun remove(token: Int)

    override fun interest(
        token: Int,
        write: WriteInterest,
    )

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause

    override fun wake()

    override fun close()
}

/** A poller for a new loop, with the best readiness scan this runtime has. */
@InternalSocketLoopApi
expect fun newSeatPoller(): SeatPoller

/** One owned platform thread, never a virtual one: the loop blocks in its poller. A daemon where the platform has the notion. */
@InternalSocketLoopApi
expect class LoopThread(
    name: String,
    body: Runnable,
) {
    fun start()

    /** Whether the calling thread is this one. */
    val isCurrent: Boolean
}

/** The monotonic clock the loop times itself with, in nanoseconds. */
@InternalSocketLoopApi
expect fun monotonicNanos(): Long

/** What the host says of a setting: its `-D` property (the process environment where there are no properties), or nothing. */
@InternalSocketLoopApi
sealed interface HostSetting {
    data object Unset : HostSetting

    class Set(
        val value: String,
    ) : HostSetting
}

@InternalSocketLoopApi
expect fun hostSetting(name: String): HostSetting

/** The processors this process may use. */
@InternalSocketLoopApi
expect fun hostProcessors(): Int
