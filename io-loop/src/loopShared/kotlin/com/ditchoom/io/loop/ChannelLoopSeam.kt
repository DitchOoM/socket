package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.Runnable
import kotlin.jvm.JvmInline

/*
 * What a ChannelLoop asks of its OS, one actual per target: NIO's selector on the JVM and Android (commonJvmMain), epoll on
 * Linux (linuxMain). The seam is at the operation level (seat a socket, set its interest, wait, wake), so a poller that
 * works by readiness (epoll, kqueue) and one that works by completion (a ring) both fit behind it. Each actual is a final
 * class, so the loop's calls into it are direct, as they were when the loop held a selector.
 */

/** Interest and readiness bits of a seated socket: the values of `java.nio.channels.SelectionKey`'s ops, so the JVM passes them through. */
@InternalIoApi
object Ops {
    const val READ = 1
    const val WRITE = 4
    const val CONNECT = 8
    const val ACCEPT = 16
}

/** Whether a poller watches a seated socket as its key asks. */
@InternalIoApi
sealed interface SeatStanding {
    data object Seated : SeatStanding

    /** The socket was closed or unseated: nothing will be ready again. */
    data object Gone : SeatStanding

    /** The system did not take the socket, or a change of its interest, for [failure]: what waits for its readiness would wait for ever. */
    class Refused(
        val failure: Exception,
    ) : SeatStanding
}

/** The proof that no poller watches a descriptor any more, made only where that became true: what may close it asks for one. */
@InternalIoApi
@JvmInline
value class OffThePoller internal constructor(
    internal val token: Int,
)

/** A socket's registration with a [SeatPoller]: its interest, and whether the OS still has it. Loop thread only. */
@InternalIoApi
expect class SeatKey {
    /** Read after the seat was made and after each change of [interest]. */
    fun standing(): SeatStanding

    /** The [Ops] the poller watches the socket for. */
    var interest: Int

    val reports: Reports
}

/**
 * The poller of a [ChannelLoop]: [Poller] for the wait and the wake, and a socket's seat for the readiness of the TCP and
 * UDP channels that are seated on the loop with interest of their own.
 */
internal expect class SeatPoller : Poller {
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
    ): PollerAnswer

    override fun remove(token: Int)

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause

    override fun wake()

    override fun close()
}

/** A poller for a new loop, with the best readiness scan this runtime has. */
internal expect fun newSeatPoller(): SeatPoller

/** One owned platform thread, never a virtual one: the loop blocks in its poller. A daemon where the platform has the notion. */
@InternalIoApi
expect class LoopThread(
    name: String,
    body: Runnable,
) {
    fun start()

    /** Whether the calling thread is this one. */
    fun isCurrent(): Boolean
}

/** The monotonic clock the loop times itself with, in nanoseconds. */
@InternalIoApi
expect fun monotonicNanos(): Long

/** What the host says of a setting: its `-D` property (the process environment where there are no properties), or nothing. */
@InternalIoApi
sealed interface HostSetting {
    data object Unset : HostSetting

    class Set(
        val value: String,
    ) : HostSetting
}

@InternalIoApi
expect fun hostSetting(name: String): HostSetting

/** The processors this process may use. */
internal expect fun hostProcessors(): Int

/** How many loops a process with [processors] has unless it says so itself: what was measured best on this runtime, 1 to 4. */
internal expect fun loopsFor(processors: Int): Int
