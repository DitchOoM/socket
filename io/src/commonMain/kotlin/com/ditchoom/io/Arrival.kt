@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlin.jvm.JvmInline

/**
 * A stream the peer opened, as the connection of a server that accepts 0-RTT hands it over at once (QUIC's `acceptEachEarly`): [Confirmed],
 * ready to read, or [Early], which arrived in 0-RTT data and has no read verbs yet. A `when` over it needs no `else`. Everywhere else a stream is
 * handed over once its peer is confirmed ([BidiStreams.acceptEach]), so there is nothing to tell apart.
 */
@ExperimentalIoApi
sealed interface Arrival<out S> {
    /** A stream whose handshake is complete: [stream] reads as soon as the peer sent anything. */
    @JvmInline
    value class Confirmed<out S>(
        val stream: S,
    ) : Arrival<S>

    /**
     * A stream that arrived before the handshake finished, so its bytes may be replayed by an attacker (RFC 9001 section
     * 4.1.1). It is a handle, not a stream: it has no read verbs. The first of [confirmed] and [acceptReplay] hands out the stream, and
     * both then answer that same stream.
     */
    abstract class Early<out S>
        @InternalIoApi
        protected constructor() : Arrival<S> {
            /** Waits for the handshake and answers the stream; the failure is the `End` the connection came to first. */
            abstract suspend fun confirmed(): Outcome<S, End>

            /** The stream now, as the app states why a replay of its bytes is harmless ([safe]). Never waits. */
            abstract fun acceptReplay(safe: ReplaySafe): S
        }
}

/** Why the app accepts a stream whose bytes may be replayed. */
@ExperimentalIoApi
sealed interface ReplaySafe {
    /** The request is idempotent: running it twice does what running it once does (RFC 9110 section 9.2.2). */
    data object Idempotent : ReplaySafe
}
