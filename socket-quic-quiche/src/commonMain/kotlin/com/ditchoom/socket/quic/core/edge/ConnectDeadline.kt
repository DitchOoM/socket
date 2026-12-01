package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.LinkClass
import com.ditchoom.socket.quic.core.conn.HandshakeRule
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.life.HandshakeProgress
import com.ditchoom.socket.quic.core.life.HandshakeReached
import com.ditchoom.socket.quic.core.life.RttSample
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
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

    /** The end of a connect whose deadline passed before its handshake sent anything: a handshake past its deadline. */
    fun passedBeforeAnySend(): ConnEnd.HandshakeTimedOut =
        ConnEnd.HandshakeTimedOut(
            HandshakeProgress(
                waited = started.elapsedNow(),
                firstSample = RttSample.None,
                prior = HandshakeRule.priorOf(LinkClass.Unknown).nanoseconds,
                link = LinkClass.Unknown,
                probes = 0,
                reached = HandshakeReached.NothingReceived,
            ),
        )

    companion object {
        /** The deadline [timeout] from now. */
        fun after(timeout: Duration): ConnectDeadline = ConnectDeadline(timeout, TimeSource.Monotonic.markNow())
    }
}
