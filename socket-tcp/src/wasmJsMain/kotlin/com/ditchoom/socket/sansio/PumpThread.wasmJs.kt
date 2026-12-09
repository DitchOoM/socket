package com.ditchoom.socket.sansio

import kotlinx.coroutines.CoroutineDispatcher

/** One thread: a pump's hand-offs already take turns on it. */
internal actual fun spreadsOverThreads(dispatcher: CoroutineDispatcher): Boolean = false
