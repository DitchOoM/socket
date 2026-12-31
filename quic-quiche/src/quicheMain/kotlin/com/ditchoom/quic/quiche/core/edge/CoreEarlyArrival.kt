package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Arrival
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReplaySafe
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/**
 * A stream the peer opened in 0-RTT data, as the app is handed it: a handle with no read verbs. [confirmed] waits for the
 * connection's handshake and answers [stream]; [acceptReplay] answers it at once, its reads no longer waiting, because the app says
 * why a replay is harmless.
 */
@OptIn(InternalIoApi::class)
internal class CoreEarlyArrival<S : CoreIncoming>(
    private val stream: S,
    private val connection: CoreConnection,
    private val receive: CoreReceiveStream,
) : Arrival.Early<S>() {
    override suspend fun confirmed(): Outcome<S, Failure> =
        connection.confirmedOutcome().fold({ Outcome.ok(stream) }, { Outcome.failed(it) })

    override fun acceptReplay(safe: ReplaySafe): S {
        when (safe) {
            is ReplaySafe.Idempotent -> receive.replaySafe()
        }
        return stream
    }
}
