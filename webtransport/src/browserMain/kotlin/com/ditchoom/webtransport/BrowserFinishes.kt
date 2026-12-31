package com.ditchoom.webtransport

import kotlinx.coroutines.CompletableDeferred

/**
 * The finishes of a session's streams that the page has not answered. The page answers one once the peer has the stream whole (W3C WebTransport,
 * the close of a `WebTransportSendStream`: "wait for the stream to enter the all data committed state"), and a close of the session cuts those it
 * has not. WebKit answers earlier, once the system took the finish, and shows nothing of what the peer acknowledged: there a close can still cut the end of
 * a stream that was answered. JavaScript has one thread, so the plain state is never shared.
 */
internal class BrowserFinishes {
    private var underWay = 0
    private var none = CompletableDeferred(Unit)

    /** [finish], which the end of the session's block waits for. */
    suspend fun <R> counted(finish: suspend () -> R): R {
        if (underWay++ == 0) none = CompletableDeferred()
        try {
            return finish()
        } finally {
            if (--underWay == 0) none.complete(Unit)
        }
    }

    /** Suspends until the page has answered every finish. */
    suspend fun awaitNone() {
        while (underWay > 0) none.await()
    }
}
