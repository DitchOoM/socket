package com.ditchoom.tcp.internal.seat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val ioThreads: CoroutineDispatcher get() = Dispatchers.IO
