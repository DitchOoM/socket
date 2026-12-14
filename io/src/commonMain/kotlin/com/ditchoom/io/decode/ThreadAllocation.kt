package com.ditchoom.io.decode

import com.ditchoom.io.InternalIoApi

/**
 * Whether the platform can say how many bytes the calling thread has allocated: the JVM can (`ThreadMXBean`); Android, Kotlin/Native
 * and JS have no cheap per-thread counter, so a callback's allocation is not measured there and [threadAllocatedBytes] is not read.
 */
@InternalIoApi
expect val threadAllocationMeasured: Boolean

/** Bytes the calling thread has allocated so far; meaningful only where [threadAllocationMeasured]. */
@InternalIoApi
expect fun threadAllocatedBytes(): Long
