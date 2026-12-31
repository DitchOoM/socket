package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/**
 * Translates a platform read that returns a [ReadBuffer] (and signals end/reset by throwing
 * [TransportException]) into the [Outcome<ReadBuffer>] outcome.
 *
 * A `TcpConnection` **is** a [com.ditchoom.io.ByteIn] and a [com.ditchoom.io.ByteOut] (no adapter), so each platform
 * socket's `read(deadline): Outcome<ReadBuffer>` wraps its throwing read body with this helper:
 *
 * ```kotlin skip="one member of an engine"
 * override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = translateRead { readRaw(deadline) }
 * ```
 *
 * - a non-empty buffer  → the buffer
 * - an empty buffer / [TransportFailure.Closed.EndOfStream] (the peer's graceful close) → [End.PeerFinished]
 * - [TransportFailure.Closed.ConnectionReset] → [End.PeerReset]
 * - a read deadline that passed → `DeadlinePassed`, the stream still open
 * - any other [TransportFailure.Closed] is thrown as it is ([TransportFailure.Closed.EndUnconfirmed] for a TLS stream cut short).
 *
 * [End.PeerFinished] promises the peer closed gracefully. A read cut short by this side's own close
 * ([ClosedFault]), a broken pipe, or a transport's typed close are not that, and
 * reporting them as `End` let a caller take a failed connection for a finished exchange.
 */
internal suspend inline fun translateRead(read: () -> ReadBuffer): Outcome<ReadBuffer, TransferFailed> =
    try {
        val buffer = read()
        if (buffer.remaining() <= 0) {
            buffer.freeIfNeeded()
            Outcome.failed(End.PeerFinished)
        } else {
            Outcome.ok(buffer)
        }
    } catch (thrown: TransportException) {
        when (thrown.failure) {
            is TransportFailure.Closed.ConnectionReset -> Outcome.failed(LinkFailures.peerReset)
            TransportFailure.Closed.EndOfStream -> Outcome.failed(End.PeerFinished)
            is TransportFailure.Timeout.Read -> Outcome.failed(LinkFailures.deadline)
            else -> throw thrown
        }
    }
