package com.ditchoom.socket.http3

import com.ditchoom.socket.http3.codec.WebTransportStreamCode
import kotlin.jvm.JvmInline

// What a WebTransport session's stream calls answer (draft-ietf-webtrans-http3-17 §4, §6): every outcome a value. A
// stream ends as its peer finished or reset it, or with its session; a connection ending under it is its session's end.

/** What a write to a session's stream came to. Any answer but [Written] ends the sending direction. */
internal sealed interface WebTransportWrite {
    /** QUIC took every byte (and the FIN, for a finishing write). */
    data object Written : WebTransportWrite

    sealed interface NotWritten : WebTransportWrite

    /** This side already finished the direction; nothing more is sent. */
    data object Finished : NotWritten

    /** Another call writes on this stream, which has one sender at a time: nothing was taken, and the direction stays open. */
    data object SenderBusy : NotWritten

    /** The value needs [neededBytes], more than the [maxBytes] a stream takes for one: nothing was taken, and the direction stays open. */
    data class TooLarge(
        val neededBytes: Int,
        val maxBytes: Int,
    ) : NotWritten

    /** The peer asked this side to stop sending, with [code] (STOP_SENDING). */
    data class PeerStopped(
        val code: WebTransportStreamCode,
    ) : NotWritten

    /** The stream's session ended, as [end] says: this side reset the stream with `WT_SESSION_GONE`. */
    data class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : NotWritten

    /** The peer's flow control held the bytes past the write's deadline, after QUIC took [bytesTaken] of them. */
    data class DeadlinePassed(
        val bytesTaken: Long,
    ) : NotWritten
}

/**
 * What one read of a session's stream came to: the value its block made of the bytes, or why there were none, as the
 * core's `ScopedRead` is shaped, so a read that returns a value allocates nothing for it.
 */
@JvmInline
internal value class WebTransportRead<out R>(
    val held: Any?,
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
        data class PeerReset(
            val code: WebTransportStreamCode,
        ) : End

        /** The stream's session ended, as [end] says; the stream was stopped with `WT_SESSION_GONE`. */
        data class SessionEnded(
            val end: WebTransportSessionEnd,
        ) : End
    }

    /** The read's deadline passed with no bytes. The stream can still be read. */
    data object DeadlinePassed : NoData

    /** A block's value that is itself a [NoData], kept apart from the reason a read had none. */
    class Kept(
        val value: Any?,
    )

    companion object {
        /** A read whose block returned [value]. */
        fun <R> data(value: R): WebTransportRead<R> = WebTransportRead(if (value is NoData) Kept(value) else value)

        /** A read that had no bytes, for [why]. */
        fun noData(why: NoData): WebTransportRead<Nothing> = WebTransportRead(why)
    }
}

/** What opening a stream in a session came to. */
internal sealed interface WebTransportStreamOpen<out S> {
    /** The stream, [stream], its header already queued as its first bytes. */
    data class Opened<out S>(
        val stream: S,
    ) : WebTransportStreamOpen<S>

    sealed interface NotOpened : WebTransportStreamOpen<Nothing>

    /** The session ended, as [end] says: no stream is opened for it (draft-17 §6). */
    data class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : NotOpened

    /** The peer's stream limit held the open past the connection's open deadline. */
    data object DeadlinePassed : NotOpened
}

/** What registering a session's stream handler came to. */
internal sealed interface WebTransportStreamsHandled {
    /** The session ended as [end] says, and every handler run for it has returned. */
    data class Ended(
        val end: WebTransportSessionEnd,
    ) : WebTransportStreamsHandled

    /** A handler was registered before: a session's peer streams have one handler. Nothing changed. */
    data object AlreadyHandled : WebTransportStreamsHandled
}
