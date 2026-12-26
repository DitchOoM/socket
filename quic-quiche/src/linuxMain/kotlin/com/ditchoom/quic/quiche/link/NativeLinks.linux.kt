@file:OptIn(ExperimentalForeignApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.PosixDatagramEngine
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.F_GETFD
import platform.posix.fcntl

/** Kotlin/Native Linux: the epoll engine, one socket per link, its descriptor watched by the loop's poller. */
@OptIn(InternalIoApi::class)
internal actual fun nativeLinks(stack: NetStack.Native): NativeLinks =
    NativeLinks(
        PosixDatagramEngine(),
        { link ->
            when (val waits = link.waits) {
                is LinkWaits.Readiness -> if (fcntl(waits.fd, F_GETFD) < 0) SocketProbe.Closed else SocketProbe.Open
                is LinkWaits.Channel, is LinkWaits.Completions, is LinkWaits.Callbacks -> SocketProbe.Closed
            }
        },
        { current ->
            socketRefOf {
                when (val waits = current()) {
                    is LinkWaits.Readiness -> PollHandle.Descriptor(waits.fd)
                    // The epoll engine's links wait on their descriptor; a link that waits otherwise has none to poll.
                    is LinkWaits.Channel, is LinkWaits.Completions, is LinkWaits.Callbacks -> PollHandle.NotPolled
                }
            }
        },
    )
