package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Delivery
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.StreamRoom
import kotlin.jvm.JvmInline
import com.ditchoom.outcome.Value

// What a WebTransport session's stream calls answer (draft-ietf-webtrans-http3-17 §4, §6): every outcome a value. A
// stream ends as its peer finished or reset it, or with its session; a connection ending under it is its session's end.

// Why a session's send did not go, grouped by what the caller does next, as the core's `Gone`, `NotNow` and `NeverThis`:
// one declaration per reason, shared by a stream's try-send and write and a session's datagram send.

/** Stop sending: nothing more goes this way, ever. */
sealed interface WebTransportGone {
    /** The stream's sending direction is over: every later send answers the same, and a wait for room wakes to it. */
    sealed interface Over :
        WebTransportGone,
        WebTransportRoom,
        WebTransportSend.NotSent,
        WebTransportWrite.NotWritten

    /** This side already finished or reset the direction. */
    data object Finished : Over

    /** The peer asked this side to stop sending, with [code] (STOP_SENDING). */
    @Value
    class PeerStopped(
        val code: WebTransportStreamCode,
    ) : Over

    /** The session ended, as [end] says: a stream of it was reset with `WT_SESSION_GONE`. */
    @Value
    class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : Over,
        WebTransportDatagramSend.NotSent

    /**
     * The peer's flow control held the bytes past the write's deadline, after QUIC took [bytesTaken] of them: the
     * direction was reset. A first write split in two (its header and a piece, then the rest) applies the deadline to
     * each part, and [bytesTaken] counts both.
     */
    @Value
    class DeadlinePassed(
        val bytesTaken: Long,
    ) : WebTransportGone,
        WebTransportWrite.NotWritten

    /** The session's CONNECT was refused: it never was, so no datagram goes for it. */
    data object SessionNotEstablished : WebTransportGone, WebTransportDatagramSend.NotSent

    /** The connection carries no datagrams: they are off on this endpoint, or the peer did not advertise them. */
    data object NotNegotiated : WebTransportGone, WebTransportDatagramSend.NotSent
}

/** Wait or retry: nothing was taken, and the direction goes on. */
sealed interface WebTransportNotNow {
    /** Another call sends on this stream, which has one sender at a time: nothing was taken. */
    data object SenderBusy : WebTransportNotNow, WebTransportSend.NotSent, WebTransportWrite.NotWritten

    /** The stream's send queue had no room for all of the value: nothing was taken. Wait with [awaitRoom] and send it again. */
    @Value
    class WindowFull internal constructor(
        private val core: NotNow.WindowFull,
        private val stream: WebTransportSendStream,
    ) : WebTransportNotNow,
        WebTransportSend.NotSent {
        /** Suspends until the queue has room, the direction is over, or [policy]'s deadline passes, as the core's wait does. */
        suspend fun awaitRoom(policy: Deadline = Deadline.UntilClosed): WebTransportRoom =
            when (val room = core.awaitRoom(policy)) {
                StreamRoom.Room -> WebTransportRoom.Room
                StreamRoom.DeadlinePassed -> WebTransportRoom.DeadlinePassed
                is Gone.Over -> stream.over(room)
            }

        override fun toString(): String = "WindowFull"
    }

    /** The connection's datagram send queue is full: wait with [awaitRoom] and send again, or drop. */
    @Value
    class QueueFull(
        /** The core's own answer. */
        val full: NotNow.QueueFull,
    ) : WebTransportNotNow,
        WebTransportDatagramSend.NotSent {
        /** Suspends until the queue has room again. */
        suspend fun awaitRoom() = full.awaitRoom()
    }
}

/** Never this value as it is: split it, then send again. The direction goes on. */
sealed interface WebTransportNeverThis {
    /**
     * The value needs [neededBytes], more than the [maxBytes] one carries: a stream's value, or a datagram's payload after
     * the session's id. Nothing was taken.
     */
    @Value
    class TooLarge(
        val neededBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : WebTransportNeverThis,
        WebTransportSend.NotSent,
        WebTransportWrite.NotWritten,
        WebTransportDatagramSend.NotSent
}

/**
 * What a try-send on a session's stream came to, as the core's `StreamSend`: [Queued], or a [WebTransportGone],
 * [WebTransportNotNow] or [WebTransportNeverThis] reason. Each answer but a too-large one is one object per stream.
 */
sealed interface WebTransportSend : Delivery {
    /** All of the value was queued, or the FIN was. It is in the send buffer, not on the wire yet. */
    data object Queued : WebTransportSend, Delivery.Pending.Queued

    sealed interface NotSent :
        WebTransportSend,
        Delivery.Undelivered.NotSent
}

/** What [WebTransportNotNow.WindowFull.awaitRoom] came to: [Room], [DeadlinePassed], or the [WebTransportGone.Over] that ended the direction. */
sealed interface WebTransportRoom {
    /** The send queue has room: send again. */
    data object Room : WebTransportRoom

    /** The deadline passed first; the direction is still open. */
    data object DeadlinePassed : WebTransportRoom
}

/**
 * What a send or write to a session's stream came to: [Written], or a [WebTransportGone], [WebTransportNotNow] or
 * [WebTransportNeverThis] reason. A [WebTransportGone] ends the sending direction.
 */
sealed interface WebTransportWrite {
    /** QUIC took every byte (and the FIN, for a finishing send). */
    data object Written : WebTransportWrite

    sealed interface NotWritten : WebTransportWrite
}

/**
 * What one read of a session's stream came to: the value its block made of the bytes, or why there were none, as the
 * core's `ScopedRead` is shaped, so a read that returns a value allocates nothing for it.
 */
@JvmInline
value class WebTransportRead<out R>
    @PublishedApi
    internal constructor(
        @PublishedApi internal val held: Any?,
    ) {
        /** [data] of the block's value, or [noData] of why the read had no bytes. */
        inline fun <T> fold(
            data: (R) -> T,
            noData: (NoData) -> T,
        ): T =
            when (val now = held) {
                is NoData -> noData(now)
                is Kept -> {
                    @Suppress("UNCHECKED_CAST")
                    data(now.value as R)
                }
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    data(now as R)
                }
            }

        /** Why a read gave its block no bytes. */
        sealed interface NoData

        /** The stream gives no more bytes. */
        sealed interface End : NoData {
            /** The peer finished the stream, and every byte it sent was read. */
            data object PeerFinished : End

            /** The peer reset the stream with [code]. */
            @Value
            class PeerReset(
                val code: WebTransportStreamCode,
            ) : End

            /** The stream's session ended, as [end] says; the stream was stopped with `WT_SESSION_GONE`. */
            @Value
            class SessionEnded(
                val end: WebTransportSessionEnd,
            ) : End
        }

        /** The read's deadline passed with no bytes. The stream can still be read. */
        data object DeadlinePassed : NoData

        /**
         * A frame a receive took broke its rule as [failure] says. The stream was stopped with the core's
         * [com.ditchoom.quic.QuicAbortCodes.brokenFrame], not a WebTransport code, and gives no more.
         */
        @Value
        class Broken(
            val failure: QuicFrameFailure,
        ) : NoData

        /** A block's value that is itself a [NoData], kept apart from the reason a read had none. */
        @PublishedApi
        internal class Kept(
            val value: Any?,
        )

        companion object {
            /** A read whose block returned [value]. */
            @PublishedApi
            internal fun <R> data(value: R): WebTransportRead<R> = WebTransportRead(if (value is NoData) Kept(value) else value)

            /** A read that had no bytes, for [why]. */
            @PublishedApi
            internal fun noData(why: NoData): WebTransportRead<Nothing> = WebTransportRead(why)
        }
    }

/** What opening a stream in a session came to. */
sealed interface WebTransportStreamOpen<out S> {
    /** The stream, [stream]. A stream's header goes out with its first send, in front of the value. */
    @Value
    class Opened<out S>(
        val stream: S,
    ) : WebTransportStreamOpen<S>

    sealed interface NotOpened : WebTransportStreamOpen<Nothing>

    /** The session ended, as [end] says: no stream is opened for it (draft-17 §6). */
    @Value
    class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : NotOpened

    /** The peer's stream limit held the open past the connection's open deadline. */
    data object DeadlinePassed : NotOpened
}

/** What registering a session's stream handler came to. */
sealed interface WebTransportStreamsHandled {
    /** The session ended as [end] says, and every handler run for it has returned. */
    @Value
    class Ended(
        val end: WebTransportSessionEnd,
    ) : WebTransportStreamsHandled

    /** A handler was registered before: a session's peer streams have one handler. Nothing changed. */
    data object AlreadyHandled : WebTransportStreamsHandled
}
