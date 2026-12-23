@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.onebrc.over

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.posix.MAP_SHARED
import platform.posix.MS_INVALIDATE
import platform.posix.O_RDWR
import platform.posix.PROT_READ
import platform.posix.SEEK_END
import platform.posix.close
import platform.posix.fsync
import platform.posix.lseek
import platform.posix.mmap
import platform.posix.msync
import platform.posix.munmap
import platform.posix.open

internal actual fun forget(path: String) {
    val fd = open(path, O_RDWR)
    check(fd >= 0 && fsync(fd) == 0) { "cannot open $path" }
    val size = lseek(fd, 0, SEEK_END)
    val pages = mmap(null, size.convert(), PROT_READ, MAP_SHARED, fd, 0)
    check(msync(pages, size.convert(), MS_INVALIDATE) == 0) { "cannot empty the cache of $path" }
    munmap(pages, size.convert())
    close(fd)
}
