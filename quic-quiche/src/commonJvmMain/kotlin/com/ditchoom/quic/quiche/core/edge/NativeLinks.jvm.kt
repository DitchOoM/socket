@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class, InternalQnetApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.QnetDatagramEngine
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.util.function.IntSupplier

/**
 * The JVM's links on the native stack (macOS, Linux, Android): the qnet engine of `:udp`, one socket per link, its descriptor watched by
 * the loop's own poller (qnet's kqueue or epoll), never the JDK's selector. A process whose stack is the JDK's (Windows, or no natives)
 * never asks: its clients' links are the JDK engine's channels.
 */
internal actual fun nativeLinks(): NativeLinks {
    val calls = qnetCallsOfThisRuntime()
    return NativeLinks.Engine(
        QnetDatagramEngine(calls),
        { link ->
            when (val waits = link.waits) {
                is LinkWaits.Readiness -> if (calls.udpError(waits.fd) < 0) SocketProbe.Closed else SocketProbe.Open
                is LinkWaits.Channel, is LinkWaits.Completions, is LinkWaits.Callbacks -> SocketProbe.Closed
            }
        },
        { current ->
            SocketRef(
                IntSupplier {
                    when (val waits = current()) {
                        is LinkWaits.Readiness -> waits.fd
                        // The qnet engine's links wait on their descriptor; a link that waits otherwise has none to poll.
                        is LinkWaits.Channel, is LinkWaits.Completions, is LinkWaits.Callbacks -> -1
                    }
                },
            )
        },
        // Off: unconnected clients with `sendmsg_x` do not wait for kernel memory on macOS (benchmarks/native/sendmsgx/netmem_probe.c), but
        // the link lane's full suite failed intermittently with them on (a different test in each of three runs, none in two runs with
        // them off), and no run saw the ENOBUFS they are meant to return. Until that is understood, a connected socket and one datagram
        // per call is what macOS gets.
        clients = ClientSockets.ConnectedToPeer,
    )
}
