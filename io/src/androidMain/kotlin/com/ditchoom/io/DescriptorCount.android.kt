package com.ditchoom.io

/** Android has no `java.lang.management`; the limit is read from `/proc/self/limits`. */
internal actual fun managementDescriptorCount(): ManagementCount = ManagementCount.NoBean

internal actual fun managementIsLinked(): Boolean = false
