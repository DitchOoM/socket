package com.ditchoom.udp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportFailure

/** [UdpSocket.resolve] where the platform looks no name up, as a browser page: a literal is its own address, and a name has none. */
@OptIn(InternalSocketApi::class)
internal fun withoutLookup(
    host: Host,
    port: Port,
): Outcome<SocketAddress, Failure> =
    when (host) {
        is Host.Literal -> Outcome.ok(SocketAddress(host.address, port))
        is Host.Name ->
            Outcome.failed(
                NotOpened(
                    TransportFailure.UnknownHost.ResolveFailed(host, ResolveFailure.Unsupported),
                    Dialed.Target(Dial(host, port)),
                ),
            )
    }
