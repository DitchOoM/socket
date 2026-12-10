package com.ditchoom.tcp

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.LinkFailures
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TimeoutContext

/**
 * Translates a platform read that returns a [ReadBuffer] (and signals end/reset by throwing
 * [SocketClosedException]) into the [Outcome<ReadBuffer>] outcome.
 *
 * A `ClientSocket` **is** a [com.ditchoom.transport.ByteStream] (no adapter), so each platform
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
    } catch (_: SocketClosedException.ConnectionReset) {
        Outcome.failed(End.PeerReset(EndCode.None))
    } catch (_: SocketClosedException.EndOfStream) {
        Outcome.failed(End.PeerFinished)
    } catch (expired: SocketTimeoutException) {
        if (expired.context is TimeoutContext.Read) Outcome.failed(LinkFailures.deadline) else throw expired
    }
