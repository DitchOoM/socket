package com.ditchoom.tcp.sansio

import com.ditchoom.io.ownWork
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual fun spreadsOverThreads(dispatcher: CoroutineDispatcher): Boolean =
    dispatcher === Dispatchers.Default || dispatcher === Dispatchers.IO || dispatcher === ownWork
