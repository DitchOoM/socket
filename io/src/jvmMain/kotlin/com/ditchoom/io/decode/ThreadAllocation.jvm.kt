package com.ditchoom.io.decode

import com.ditchoom.io.InternalIoApi
import java.lang.management.ManagementFactory

private val bean: com.sun.management.ThreadMXBean? =
    try {
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
    } catch (_: Throwable) {
        null
    }

@InternalIoApi
actual val threadAllocationMeasured: Boolean = bean != null

@InternalIoApi
actual fun threadAllocatedBytes(): Long = bean?.currentThreadAllocatedBytes ?: 0L
