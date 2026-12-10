package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.ReceiveOnly
import com.ditchoom.api.proto.Redelivery
import com.ditchoom.api.proto.StreamLanes

/** What a generator writes for [AlertApi]: the lane's messages are redelivered, so no request answering is needed. */
fun <C> AlertApi.Companion.over(origin: C): AlertApi
    where C : StreamLanes, C : Redelivery = AlertStandIn

/** The stand-in: no lane ever opens. */
private object AlertStandIn : AlertApi {
    override suspend fun <R> alerts(block: suspend ReceiveOnly<Alert>.() -> R): R = noLaneToRun()
}
