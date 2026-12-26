package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.loop.SeatKey
import com.ditchoom.tcp.WhileDialing
import kotlinx.coroutines.CancellableContinuation

/** A seat's key on its loop. Loop thread only. */
internal sealed interface SeatPlace {
    data object Unregistered : SeatPlace

    class Registered(
        val key: SeatKey,
    ) : SeatPlace

    data object Detached : SeatPlace
}

/** A connect waiting for the loop to see it finish. */
internal sealed interface SeatConnect {
    data object None : SeatConnect

    class Waiting(
        val caller: CancellableContinuation<Unit>,
        val dialing: WhileDialing,
    ) : SeatConnect
}

/** Whether a seat was closed, and why. */
internal sealed interface SeatLife {
    data object Open : SeatLife

    class Closed(
        val cause: Throwable,
    ) : SeatLife
}

/** How far a graceful close is ([TcpSeat.finish]). Loop thread only. */
internal enum class SeatGoodbye {
    NotAsked,

    /** The message with a part out still goes, and what the peer sends is dropped. */
    LastMessage,

    /** As [LastMessage], and the peer's own end came: nothing is left to read. */
    LastMessageAlone,

    /** Our direction ended, and what the peer still sends is dropped until its end. */
    Said,
}

/** Whether a graceful close still waits for a write. Loop thread only. */
internal enum class SeatWrites { Going, Over }
