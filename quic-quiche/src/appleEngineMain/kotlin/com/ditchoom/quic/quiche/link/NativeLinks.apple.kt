@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.link

import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.udp.DarwinDatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi

/**
 * Apple: a client's connected socket is a Network.framework connection and a server's any-peer socket a POSIX socket, both opened by
 * [DarwinDatagramEngine]. The loop's poller watches the POSIX socket's descriptor; a connection calls back and is read every pass.
 */
internal actual fun nativeLinks(stack: NetStack.Native): NativeLinks {
    val engine = DarwinDatagramEngine()
    return NativeLinks(
        engine,
        { link -> if (engine.isOpen(link)) SocketProbe.Open else SocketProbe.Closed },
        { current ->
            socketRefOf {
                when (val waits = current()) {
                    is LinkWaits.Readiness -> PollHandle.Descriptor(waits.fd)
                    // A connection calls back: nothing for the poller to watch.
                    is LinkWaits.Callbacks, is LinkWaits.Channel, is LinkWaits.Completions -> PollHandle.NotPolled
                }
            }
        },
        clients = ClientSockets.ConnectedAlongThePath,
    )
}
