package com.ditchoom.http.client

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** No threads of its own here: each connection is pumped on a one-at-a-time view of `Dispatchers.Default` ([pumpOf]). */
internal actual fun defaultPump(): CoroutineDispatcher = Dispatchers.Default
