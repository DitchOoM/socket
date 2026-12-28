package com.ditchoom.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

@InternalIoApi
actual val ownWork: CoroutineDispatcher get() = Dispatchers.Default

@InternalIoApi
actual val ownPumps: CoroutineDispatcher get() = Dispatchers.Default
