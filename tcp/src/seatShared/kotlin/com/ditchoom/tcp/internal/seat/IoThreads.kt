package com.ditchoom.tcp.internal.seat

import kotlinx.coroutines.CoroutineDispatcher

/** `Dispatchers.IO`, which each platform declares in a place of its own. */
internal expect val ioThreads: CoroutineDispatcher
