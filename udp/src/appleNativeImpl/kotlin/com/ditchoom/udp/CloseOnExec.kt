package com.ditchoom.udp

import platform.posix.FD_CLOEXEC
import platform.posix.F_SETFD
import platform.posix.fcntl

/**
 * Marks [fd] close-on-exec and returns it. Darwin has no `SOCK_CLOEXEC` for `socket(2)` or `pipe2`, so the flag is set after the
 * call: a program this process starts then does not inherit the descriptor, which would otherwise keep a closed socket's port taken
 * and its peer waiting until that program ends. A negative [fd] (a failed call) is returned as it is.
 */
internal fun closeOnExec(fd: Int): Int {
    if (fd >= 0) fcntl(fd, F_SETFD, FD_CLOEXEC)
    return fd
}
