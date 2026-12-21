package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.Ledgers
import kotlin.coroutines.coroutineContext

/** The ledgers of the endpoint this coroutine runs under, or new ones: the endpoint is the caller's when the caller made them. */
internal suspend fun endpointLedgers(): Ledgers = coroutineContext[Ledgers] ?: Ledgers()
