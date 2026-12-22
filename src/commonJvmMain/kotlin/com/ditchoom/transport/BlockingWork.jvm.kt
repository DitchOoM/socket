package com.ditchoom.transport

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val blockingWork: CoroutineDispatcher = Dispatchers.IO

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal actual fun descriptorLimitOnBlockingWork(): com.ditchoom.io.DescriptorLimit =
    com.ditchoom.io.askDescriptorLimit(
        com.ditchoom.io.OffCaller
            .vouchedOwnThread(),
    )
