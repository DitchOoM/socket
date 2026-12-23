package com.ditchoom.network

import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.fcntl
import platform.posix.getdtablesize
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A program this process starts gets none of the descriptors the monitor opens: one it got would hold the netlink socket and the
 * reader's wake-up pipe open after the monitor was closed here. Every descriptor of the process is read with `fcntl(fd, F_GETFD)`,
 * whatever it is (the netlink socket, both ends of the pipe): none is looked for by kind.
 */
class LinuxMonitorDescriptorsStayHereTest {
    private fun inheritedDescriptors(): Set<Int> =
        buildSet {
            for (fd in 0 until getdtablesize()) {
                val flags = fcntl(fd, F_GETFD)
                if (flags >= 0 && flags and FD_CLOEXEC == 0) add(fd)
            }
        }

    @Test
    fun noDescriptorOfTheMonitorGoesToAProgramThisProcessStarts() {
        val before = inheritedDescriptors()
        val monitor = LinuxNetworkMonitor()
        val left = inheritedDescriptors() - before
        monitor.close()
        assertEquals(
            emptySet(),
            left,
            "descriptors of the netlink socket and the wake-up pipe, and of what the first look at the network opened",
        )
    }
}
