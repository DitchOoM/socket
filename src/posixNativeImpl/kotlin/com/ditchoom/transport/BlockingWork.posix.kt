package com.ditchoom.transport

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val blockingWork: CoroutineDispatcher = Dispatchers.IO

internal actual fun descriptorLimitOnBlockingWork(): com.ditchoom.io.DescriptorLimit = com.ditchoom.io.readDescriptorLimit()
