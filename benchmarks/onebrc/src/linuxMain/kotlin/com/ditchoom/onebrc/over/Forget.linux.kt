package com.ditchoom.onebrc.over

import platform.posix.O_RDWR
import platform.posix.POSIX_FADV_DONTNEED
import platform.posix.close
import platform.posix.fsync
import platform.posix.open
import platform.posix.posix_fadvise

internal actual fun forget(path: String) {
    val fd = open(path, O_RDWR)
    check(fd >= 0 && fsync(fd) == 0 && posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED) == 0) { "cannot empty the cache of $path" }
    close(fd)
}
