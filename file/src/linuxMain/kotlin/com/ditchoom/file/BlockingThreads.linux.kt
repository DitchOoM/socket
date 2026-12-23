package com.ditchoom.file

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val blockingThreads: CoroutineDispatcher get() = Dispatchers.IO
