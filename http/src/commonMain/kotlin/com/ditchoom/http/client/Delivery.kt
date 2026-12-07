package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import kotlinx.coroutines.flow.FlowCollector

/**
 * Where [Exchange.receiveEach] hands a streamed response's pieces to their handler. Each piece is valid only inside the
 * handler and is released when it returns or throws, either way.
 */
@ExperimentalHttpApi
public sealed interface PieceDelivery {
    /**
     * On the caller's dispatcher (off a main thread, see [HttpSettings.dispatcher]), the default: [each] may suspend,
     * and each piece the connection reads is handed over to the caller's thread.
     */
    public class CallerDispatcher(
        public val each: FlowCollector<ReadBuffer>,
    ) : PieceDelivery

    /**
     * On the connection's own pump thread, as each piece is read: no hand-off per piece, and the caller is resumed once,
     * when the response ends. [each] must not block or wait: while it runs, its connection reads nothing, and every
     * other connection pinned to the same pump thread (see [HttpSettings.dispatcher]) waits for its turn. Connections
     * on other pump threads go on. What [each] throws ends the connection and is rethrown by `receiveEach`.
     */
    public class ConnectionThread(
        public val each: PieceHandler,
    ) : PieceDelivery
}

/** A handler of a streamed response's pieces on the connection's thread ([PieceDelivery.ConnectionThread]). */
@ExperimentalHttpApi
public fun interface PieceHandler {
    /** One piece of the content, valid only until this returns. */
    public fun piece(bytes: ReadBuffer)
}
