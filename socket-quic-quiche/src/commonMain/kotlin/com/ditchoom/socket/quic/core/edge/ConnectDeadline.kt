package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.QuicPreSendHold
import com.ditchoom.socket.quic.core.life.ConnEnd
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A connect's one deadline, set at its entry from its timeout: name resolution, the wait for the setup lane, the socket's
 * open, the handshake and the server's check each read what is left of it, and none keeps a timer of its own.
 */
internal class ConnectDeadline private constructor(
    private val timeout: Duration,
    private val started: TimeSource.Monotonic.ValueTimeMark,
) {
    /** What is left of the deadline; zero once it passed. */
    fun remaining(): Duration = (timeout - started.elapsedNow()).coerceAtLeast(Duration.ZERO)

    /** The server's check's share: what the handshake left of the same deadline. */
    fun budget(): HandshakeBudget = HandshakeBudget(timeout, started)

    /** The end of a connect whose deadline passed before its handshake sent anything, with [held] still holding it. */
    fun passedBeforeAnySend(held: QuicPreSendHold): ConnEnd.NeverSent = ConnEnd.NeverSent(started.elapsedNow(), held)

    companion object {
        /** The deadline [timeout] from now. */
        fun after(timeout: Duration): ConnectDeadline = ConnectDeadline(timeout, TimeSource.Monotonic.markNow())
    }
}
