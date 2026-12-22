package com.ditchoom.io

import com.sun.management.UnixOperatingSystemMXBean
import java.lang.management.ManagementFactory

/** A `getrlimit` that opens nothing. A runtime image without `jdk.management` lacks the class: [LinkageError], so null. */
internal actual fun managementDescriptorCount(): Long? =
    try {
        (ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean)?.maxFileDescriptorCount
    } catch (_: LinkageError) {
        null
    }
