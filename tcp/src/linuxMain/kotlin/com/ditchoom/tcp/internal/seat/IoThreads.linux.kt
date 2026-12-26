package com.ditchoom.tcp.internal.seat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val ioThreads: CoroutineDispatcher get() = Dispatchers.IO
