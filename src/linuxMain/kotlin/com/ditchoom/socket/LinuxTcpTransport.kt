@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket

import com.ditchoom.socket.loop.HostSetting
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.hostSetting

/** What carries this process's TCP on Linux. */
internal enum class LinuxTcpTransport {
    /** Direct calls on the caller's thread, and a shared io_uring to wait. */
    IoUring,

    /** The owned loops of the JVM, over epoll. */
    Epoll,

    ;

    companion object {
        /** The environment's choice, for tests and benchmarks: `io_uring` (the default) or `epoll`. */
        const val SETTING = "SOCKET_LINUX_TCP"

        /** An unknown value fails loudly rather than pick one silently. */
        fun named(value: String): LinuxTcpTransport =
            when (value) {
                "io_uring" -> IoUring
                "epoll" -> Epoll
                else -> throw IllegalArgumentException("$SETTING takes io_uring or epoll, got '$value'")
            }
    }
}

internal val linuxTcpTransport: LinuxTcpTransport by lazy(LazyThreadSafetyMode.PUBLICATION) {
    when (val set = hostSetting(LinuxTcpTransport.SETTING)) {
        is HostSetting.Set -> LinuxTcpTransport.named(set.value)
        HostSetting.Unset -> LinuxTcpTransport.IoUring
    }
}
