package com.ditchoom.transport

import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix._SC_OPEN_MAX
import platform.posix.sysconf

/**
 * `sysconf(_SC_OPEN_MAX)`, which is `RLIMIT_NOFILE`'s soft limit on Linux and Darwin and opens nothing (Kotlin/Native's
 * Linux posix bindings have no `getrlimit`). An unlimited or unreadable limit is [DescriptorLimit.Unreadable].
 */
@InternalSocketApi
actual fun readDescriptorLimit(): DescriptorLimit {
    val max = sysconf(_SC_OPEN_MAX)
    return if (max > 0) DescriptorLimit.Soft(max.toLong()) else DescriptorLimit.Unreadable
}

internal actual fun platformEmfile(): Int = EMFILE

internal actual fun platformEnfile(): Int = ENFILE
