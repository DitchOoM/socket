package com.ditchoom.io.testkit.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

internal actual suspend fun <T> onSmallStack(body: suspend CoroutineScope.() -> T): T =
    Executors
        .newSingleThreadExecutor { Thread(null, it, "small-stack", STACK_BYTES) }
        .asCoroutineDispatcher()
        .use { withContext(it, body) }

private const val STACK_BYTES = 256L * 1024
