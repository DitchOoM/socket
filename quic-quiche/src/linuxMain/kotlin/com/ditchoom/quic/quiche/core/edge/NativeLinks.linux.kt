@file:OptIn(ExperimentalForeignApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.udp.LinkProbe
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.udp.EpollDatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.F_GETFD
import platform.posix.fcntl

/** Kotlin/Native Linux: the epoll engine, one socket per link, its descriptor watched by the loop's poller. */
@OptIn(InternalIoApi::class)
internal actual fun nativeLinks(): NativeLinks =
    NativeLinks.Engine(
        EpollDatagramEngine(),
        LinkProbe { link ->
            when (val waits = link.waits) {
                is LinkWaits.Readiness -> if (fcntl(waits.fd, F_GETFD) == -1) SocketProbe.Closed else SocketProbe.Open
                else -> SocketProbe.Closed
            }
        },
        { waits ->
            when (waits) {
                is LinkWaits.Readiness -> socketRefOf { PollHandle.Descriptor(waits.fd) }
                else -> throw IllegalStateException("a linked socket on the native stack waits on its descriptor")
            }
        },
    )
