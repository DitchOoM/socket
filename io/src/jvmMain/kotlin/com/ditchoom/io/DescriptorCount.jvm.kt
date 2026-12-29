@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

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

/** The class is looked at by its literal, which loads it without running it; a runtime image without `java.management` lacks it. */
internal actual fun managementIsLinked(): Boolean =
    try {
        val _ = ManagementFactory::class.java
        true
    } catch (_: LinkageError) {
        false
    }
