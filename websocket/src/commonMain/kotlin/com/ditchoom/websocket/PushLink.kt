package com.ditchoom.websocket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor

/**
 * A platform WebSocket as the browser has it: the platform owns the framing and the handshake, pushes each inbound message
 * whole, and cannot be told to hold input back. The binding of one platform (the browser's `WebSocket`) implements this;
 * [PushTransport] turns it into a sans-io transport.
 */
internal interface PushLink {
    /** Bytes handed to [send] that the platform has not yet written: the only room signal there is. */
    val bufferedAmount: Long

    /** Sends [bytes] (position to limit) as one message of [kind]. The platform has its own copy when this returns. */
    fun send(
        kind: WsKind,
        bytes: ReadBuffer,
    )

    /** Starts the close handshake with [code] (one the platform may send) and [reason]. */
    fun close(
        code: Int,
        reason: String,
    )

    /** Starts the close handshake with no code, where a code may not be sent. */
    fun closeWithoutCode()

    /** Lets go of the platform object: no event is delivered after this. */
    fun drop()
}

/** Where a [PushLink] reports. Called one at a time, in order. */
internal interface PushListener {
    /** A whole message arrived; [bytes] is owned by the listener from now on. */
    fun message(
        kind: WsKind,
        bytes: ReadBuffer,
    )

    /** The platform's connection is over: the close frame's [code] and [reason], or 1006 for a link that went away. */
    fun closed(
        code: Int,
        reason: String,
    )
}

/** Dials one platform WebSocket. */
internal fun interface PushConnector {
    /** Answers once the connection is open or it is known that it will not be; cancelling it abandons the dial. */
    suspend fun open(listener: PushListener): PushOpen
}

/** How a dial answered. */
internal sealed interface PushOpen {
    class Up(
        val link: PushLink,
    ) : PushOpen

    object Refused : PushOpen
}

/** Why a WebSocket link was never made. */
public sealed interface WsDialFailure : WebSocketFailure {
    /** The platform refused or could not reach the server (it says no more than that). */
    public data object Refused : WsDialFailure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/WebSocket/Dial/Refused"
    }

    /** The upgrade was not answered within [WsRequest.handshakeWithin]. */
    public data object Unanswered : WsDialFailure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/WebSocket/Dial/Unanswered"
    }
}
