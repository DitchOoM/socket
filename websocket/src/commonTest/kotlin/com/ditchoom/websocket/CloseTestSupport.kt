package com.ditchoom.websocket

import com.ditchoom.outcome.End
import kotlin.test.fail

/** [text] as a close reason a test knows is short enough. */
fun reasonOf(text: String): CloseReason =
    when (val made = CloseReason.of(text)) {
        is CloseReason.Made.Ok -> made.reason
        is CloseReason.Made.TooLong -> fail("the test's reason is ${made.utf8Bytes} bytes")
    }

/** [WebSocket.close] with a reason as text, answering the end the link came to. */
suspend fun WebSocket.closeEnd(
    code: SendableCloseCode,
    text: String,
): End =
    when (val closed = close(code, reasonOf(text))) {
        is WsClose.Ended -> closed.end
        is WsClose.NotSendableHere -> fail("${closed.code} cannot be sent here")
    }
