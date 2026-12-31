package com.ditchoom.websocket

import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.LaneWake

/**
 * What a WebSocket carrier offers the machine it carries, beyond bytes and `Mark.EndOfMessage`: the type of messages.
 * A capability: the machine finds it with `session.capability<WsMessages, _>(…)` on its link's stack. Lane only.
 */
public interface WsMessages {
    /** The type of the inbound message whose bytes are being offered now (valid inside `onBytes`). */
    public val receiving: WsKind

    /**
     * Whether the text offered is checked: [WsTextCheck.Checked] when each piece of a text message was validated in place before it was
     * offered (RFC 6455 §8.1; the connection failed with 1007 otherwise), [WsTextCheck.Tolerated] when the application waived it.
     */
    public val textCheck: WsTextCheck

    /**
     * The link's lane wake. A machine that [pause]d because its reader had not finished with the last piece calls it when the reader
     * has: the lane then flushes, and the machine [resume]s there. Any thread.
     */
    public val wake: LaneWake

    /**
     * Takes no bytes until [resume]: call it from `onBytes`, having read nothing of what was offered, when a reader still holds the
     * last piece. The carrier leaves the bytes with the link (or keeps its own) rather than joining them into the message, and
     * offers them again, whole, after [resume]. A pause is ended only by the machine; `Want.Hold` ends at any flush. Lane only.
     */
    public fun pause()

    /** Takes bytes again, and answers `Next.Reoffer` from the flush that calls it. Lane only. */
    public fun resume()

    /** Sends the next outbound message (the one the next write starts) as [kind]. */
    public fun sending(kind: WsKind)

    /**
     * The close frame our `cut(Mark.Finished)` sends: [code] and [reason]. Without a call, 1000 and no reason.
     */
    public fun closeWith(
        code: SendableCloseCode,
        reason: CloseReason,
    )
}

/** What [WebSocket.close] came to. */
public sealed interface WsClose {
    /** Our close frame went out and the link ended with [end]: [End.WeClosed] when the peer answered it. */
    @Value
    public class Ended(
        public val end: End,
    ) : WsClose

    /** The platform cannot send [code]: no frame went out and the link is as it was. */
    @Value
    public class NotSendableHere(
        public val code: SendableCloseCode,
    ) : WsClose
}

/**
 * What a carrier hands the machine above it inside this library, beside [WsMessages]: the buffer library's proof for the text message
 * whose last piece is being offered ([com.ditchoom.sansio.Mark.EndOfMessage]), checked by the validator as the pieces arrived. Every text
 * message that is checked has its own proof, covering exactly its bytes; no outside type can claim one.
 */
internal interface WsTextProofs {
    val textProof: Utf8Checked
}
