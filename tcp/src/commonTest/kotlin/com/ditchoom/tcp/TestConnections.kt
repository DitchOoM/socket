package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.transport.tls.Tls

/** The connection an app would hold over this engine in a test that never dials: ports 1 and 2, no TLS. */
internal fun TcpEngine.asTestConnection(): TcpConnection =
    asConnection(ConnectionEnds(ConnectionPort.Known(Port(1)), ConnectionPort.Known(Port(2))), Tls.None)
