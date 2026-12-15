package com.ditchoom.io.decode

import com.ditchoom.io.InternalIoApi

/** Android's ART has no per-thread allocation counter on the API surface this library targets. */
@InternalIoApi
actual val threadAllocationMeasured: Boolean = false

@InternalIoApi
actual fun threadAllocatedBytes(): Long = 0L
