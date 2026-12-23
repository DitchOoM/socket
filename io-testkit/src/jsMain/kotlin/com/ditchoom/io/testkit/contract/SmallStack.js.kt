package com.ditchoom.io.testkit.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
internal actual suspend fun <T> onSmallStack(body: suspend CoroutineScope.() -> T): T =
    withContext(Dispatchers.Default.limitedParallelism(1), body)
