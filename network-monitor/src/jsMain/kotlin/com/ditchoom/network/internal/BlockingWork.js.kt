package com.ditchoom.network.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val blockingWork: CoroutineDispatcher = Dispatchers.Default
