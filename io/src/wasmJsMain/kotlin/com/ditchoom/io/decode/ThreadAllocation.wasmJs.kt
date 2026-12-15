package com.ditchoom.io.decode

import com.ditchoom.io.InternalIoApi

/** Wasm has no per-thread allocation counter. */
@InternalIoApi
actual val threadAllocationMeasured: Boolean = false

@InternalIoApi
actual fun threadAllocatedBytes(): Long = 0L
