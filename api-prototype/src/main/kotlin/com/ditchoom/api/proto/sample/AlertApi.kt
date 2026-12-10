package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.Channel
import com.ditchoom.api.proto.ReceiveOnly

/** The alert API: what a generator writes for an origin that carries a lane and redelivers its messages. */
interface AlertApi {
    /** Every alert, in the order the origin sent them. */
    @Channel("/alerts")
    suspend fun <R> alerts(block: suspend ReceiveOnly<Alert>.() -> R): R

    /** Where the generated factory of this API hangs. */
    companion object
}
