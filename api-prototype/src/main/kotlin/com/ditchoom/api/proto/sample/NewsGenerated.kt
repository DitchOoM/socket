package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.HttpExchange
import com.ditchoom.api.proto.ReceiveOnly
import com.ditchoom.api.proto.Reconnect
import com.ditchoom.api.proto.Resumable

/** What a generator writes for [NewsApi]: the origin answers a request and resumes the lane it ends. */
fun <C> NewsApi.Companion.over(origin: C): NewsApi
    where C : HttpExchange, C : Resumable = NewsStandIn

/** The stand-in: no lane ever opens. */
private object NewsStandIn : NewsApi {
    override suspend fun <R> headlines(
        reconnect: Reconnect,
        block: suspend ReceiveOnly<Headline>.() -> R,
    ): R = noLaneToRun()
}
