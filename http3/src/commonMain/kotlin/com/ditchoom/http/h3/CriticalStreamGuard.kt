@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The per-connection authority on what the peer may do to a critical unidirectional stream — the
 * control stream and the two QPACK instruction streams (RFC 9114 §6.2 / §6.2.1, RFC 9204 §4.2). One
 * instance per connection, shared by both roles: the client's router and the server's uni-stream
 * handler face the same peer behaviour, and the RFCs write these rules for "either" endpoint rather
 * than per role.
 *
 * Two things are policed here, both connection errors:
 * - opening a **second** instance of one ([claim] — `H3_STREAM_CREATION_ERROR`), and
 * - **closing** one ([peerClosed] — `H3_CLOSED_CRITICAL_STREAM`).
 *
 * ## Why this is enforced rather than assumed
 *
 * Both roles route each peer-initiated stream in its own coroutine, then dispatch on the stream-type
 * prefix with no memory of what came before. So a peer that opens two QPACK **encoder** streams gets
 * two coroutines feeding one [QpackDecoder], whose driver is written for a single feeder: it
 * captures the table's insert count under one lock and reports it under another, which is safe only
 * while nothing else can insert in between. The same shape applies to a second control stream (two
 * SETTINGS readers) and a second decoder stream (two writers into one [QpackEncoder]).
 *
 * The RFCs call the duplicate a connection error, which is also the cheapest correct answer: one
 * compare-and-set, and every downstream single-reader assumption is restored at the door instead of being
 * defended separately in each component.
 */
@ExperimentalHttpApi
@InternalHttpApi
public class CriticalStreamGuard {
    // A bit for each type claimed, by its ordinal.
    private val claimed = AtomicInt(0)

    /**
     * Claim [type] for this connection. Returns `null` when this is its first instance — the caller
     * proceeds — or the [Http3Violation] to abort the connection with when the peer has opened it
     * before. A violation rather than a `Boolean`, so the caller cannot forget which error code the
     * duplicate carries. Safe from any thread: of two claims at once, one is first.
     */
    public fun claim(type: CriticalStreamType): Http3Violation? = claim(type) {}

    /** [claim], with [afterLoad] run between reading what is claimed and trying to change it, for a test to interleave there. */
    internal inline fun claim(
        type: CriticalStreamType,
        afterLoad: () -> Unit,
    ): Http3Violation? {
        val bit = 1 shl type.ordinal
        while (true) {
            val now = claimed.load()
            if (now and bit != 0) return Http3Violation.Streams.DuplicateCriticalStream(type)
            afterLoad()
            if (claimed.compareAndSet(now, now or bit)) return null
        }
    }

    /**
     * The violation for the reader of this connection's [type] stream having seen end-of-stream.
     *
     * End-of-stream is the peer's FIN and nothing else: a read on a stream whose connection ends without
     * one — our close, the peer's CONNECTION_CLOSE, an idle timeout — throws the transport's close
     * exception instead, and the routers treat that as the connection
     * ending. So the verdict comes from what the read returned, never from when it returned: RFC 9114
     * §6.2.1 and RFC 9204 §4.2 make closing a critical stream a connection error "at any point".
     *
     * Returned rather than chosen by the caller for the same reason as [claim]: the error code travels
     * with the violation.
     */
    public fun peerClosed(type: CriticalStreamType): Http3Violation = Http3Violation.Streams.ClosedCriticalStream(type)
}
