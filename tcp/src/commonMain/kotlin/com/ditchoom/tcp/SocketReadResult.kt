package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure

/**
 * Translates a platform read that returns a [ReadBuffer] (and signals end/reset by throwing
 * [SocketClosedException]) into the [Outcome<ReadBuffer>] outcome.
 *
 * A `TcpConnection` **is** a [com.ditchoom.io.ByteIn] and a [com.ditchoom.io.ByteOut] (no adapter), so each platform
 * socket's `read(deadline): Outcome<ReadBuffer>` wraps its throwing read body with this helper:
 *
 * ```kotlin
 * override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = translateRead { readRaw(deadline) }
 * ```
 *
 * - a non-empty buffer  → the buffer
 * - an empty buffer / [SocketClosedException.EndOfStream] (the peer's graceful close) → [End.PeerFinished]
 * - [SocketClosedException.ConnectionReset] → [End.PeerReset]
 * - a read deadline that passed → `DeadlinePassed`, the stream still open
 * - any other [SocketClosedException] is thrown as it is ([SocketClosedException.EndUnconfirmed] for a TLS stream cut short).
 *
 * [End.PeerFinished] promises the peer closed gracefully. A read cut short by this side's own close
 * ([SocketClosedException.General]), a broken pipe, or a transport's typed close are not that, and
 * reporting them as `End` let a caller take a failed connection for a finished exchange.
 */
internal suspend inline fun translateRead(read: () -> ReadBuffer): Outcome<ReadBuffer> =
    try {
        val buffer = read()
        if (buffer.remaining() <= 0) {
            buffer.freeIfNeeded()
            Outcome.failed(End.PeerFinished)
        } else {
            Outcome.ok(buffer)
        }
    } catch (thrown: TransportException) {
        if (thrown.failure !is TransportFailure.Closed.ConnectionReset) throw thrown
        Outcome.failed(LinkFailures.peerReset)
    } catch (thrown: TransportException) {
        if (thrown.failure !is TransportFailure.Closed.EndOfStream) throw thrown
        Outcome.failed(End.PeerFinished)
    } catch (expired: TransportException) {
        if (expired.failure !is TransportFailure.Timeout) throw expired
        if (expired.context is TimeoutContext.Read) Outcome.failed(LinkFailures.deadline) else throw expired
    }
