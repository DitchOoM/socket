package com.ditchoom.io

import com.sun.management.UnixOperatingSystemMXBean
import java.lang.management.ManagementFactory

/** A `getrlimit` that opens nothing. A runtime image without `jdk.management` lacks the class: [LinkageError], so no bean. */
internal actual fun managementDescriptorCount(): ManagementCount =
    try {
        when (val bean = ManagementFactory.getOperatingSystemMXBean()) {
            is UnixOperatingSystemMXBean -> ManagementCount.Of(bean.maxFileDescriptorCount)
            else -> ManagementCount.NoBean
        }
    } catch (_: LinkageError) {
        ManagementCount.NoBean
    }
