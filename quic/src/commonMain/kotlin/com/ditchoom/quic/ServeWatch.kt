@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Rides the coroutine context of a serve that is observed: the server's core reads it as it binds, so the connections it
 * accepts are built telling [watch]. A serve without it tells nothing and allocates nothing for the telling.
 */
@InternalQuicApi
class ServeWatch(
    val watch: Watch.On,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ServeWatch>
}
