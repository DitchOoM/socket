package com.ditchoom.socket.tcp.sansio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual fun spreadsOverThreads(dispatcher: CoroutineDispatcher): Boolean =
    dispatcher === Dispatchers.Default || dispatcher === Dispatchers.IO
