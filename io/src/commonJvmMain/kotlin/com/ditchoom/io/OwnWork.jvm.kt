package com.ditchoom.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

// With a kotlinx.coroutines that has the cure of #4528 (1.12.0) both values are `Dispatchers.Default` again.
@InternalIoApi
actual val ownWork: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(Runtime.getRuntime().availableProcessors().coerceAtLeast(2))

// A view as wide as the scheduler allows is the scheduler of Dispatchers.IO itself, with no queue of its own to fill.
@InternalIoApi
actual val ownPumps: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)
