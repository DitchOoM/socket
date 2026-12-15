package com.ditchoom.io.decode

import com.ditchoom.io.InternalIoApi

/** Kotlin/Native has no per-thread allocation counter (its allocation is counted whole-process only, by the collector). */
@InternalIoApi
actual val threadAllocationMeasured: Boolean = false

@InternalIoApi
actual fun threadAllocatedBytes(): Long = 0L
