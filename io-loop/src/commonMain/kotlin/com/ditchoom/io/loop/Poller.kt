package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** What a [Poller] made of a change to what it watches. */
@InternalIoApi
sealed interface PollerAnswer {
    /** It watches as asked, or has nothing to watch: a token it does not hold, a socket whose readiness comes another way. */
    data object Taken : PollerAnswer

    /**
     * The system refuses to watch this one socket, as [failure] says: out of memory, its limit of watches, a descriptor or channel closed
     * under the loop. The socket would never be reported, so its owner treats it as failed; the poller watches the others on.
     */
    class Refused(
        val failure: Throwable,
    ) : PollerAnswer
}

/** The loop's one blocking call and readiness, one implementation per network stack (kqueue, epoll, the JDK's selector). */
@InternalIoApi
@MustUseReturnValues
interface Poller {
    /** Watches [socket] for readability and reports it as [token]; a refused one is not watched, and its token may be given to another. */
    fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer

    /** Stops watching the socket reported as [token]; the token may be given to another socket afterwards. */
    fun remove(token: Int)

    /**
     * From here on [token]'s socket is reported as [write] says, until the next call or until it is added again. A refused one is reported
     * as before, or not at all.
     */
    fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer

    /**
     * Blocks until a socket is ready, [wake] is called or [until] passes, timed from [now], the loop's reading as its pass
     * ended; fills [ready] with the ready tokens.
     *
     * A wait that ends with [WakeCause.Deadline] says only that nothing else ended it: it may be a timer tick (some milliseconds
     * on Windows) before [until], because a system counts its waits in its own units. Whoever calls this reads its own clock after the
     * return and takes a deadline as due only when that clock has reached it (the loop's pass does: `LoopPort.fireDue`); a wait
     * that is short of its time is waited again, for the rest.
     */
    @IgnorableReturnValue
    fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause

    /** Any thread. Makes the current or next [await] return. */
    fun wake()

    /** Frees the poller once: a second close, and any call after it, never reaches what was freed. */
    fun close()
}
