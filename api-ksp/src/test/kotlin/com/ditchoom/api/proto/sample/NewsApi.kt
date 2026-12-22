package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.ReceiveOnly
import com.ditchoom.api.proto.Reconnect
import com.ditchoom.api.proto.Sse

/** The news API: what a generator writes for an origin that pushes and can resume. */
interface NewsApi {
    /** Every headline, reconnecting as [reconnect] says whenever the origin ends the lane. */
    @Sse("/news")
    suspend fun <R> headlines(
        reconnect: Reconnect = Reconnect.Backoff(initialMillis = 3_000, maxMillis = 60_000),
        block: suspend ReceiveOnly<Headline>.() -> R,
    ): R

    /** Where the generated factory of this API hangs. */
    companion object
}
