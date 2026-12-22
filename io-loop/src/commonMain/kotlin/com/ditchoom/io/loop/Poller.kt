package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** The loop's one blocking call and readiness, one implementation per [NetStack] variant. */
@InternalIoApi
interface Poller {
    /** Watches [socket] for readability and reports it as [token]. */
    fun add(
        socket: SocketRef,
        token: Int,
    )

    /** Stops watching the socket reported as [token]; the token may be given to another socket afterwards. */
    fun remove(token: Int)

    /** From here on [token]'s socket is reported as [write] says, until the next call or until it is added again. */
    fun interest(
        token: Int,
        write: WriteInterest,
    )

    /**
     * Blocks until a socket is ready, [wake] is called or [until] passes, timed from [now], the loop's reading as its pass
     * ended; fills [ready] with the ready tokens.
     */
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
