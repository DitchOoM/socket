package com.ditchoom.quic.quiche.core.ready

/**
 * `socket.quic.client.io=link` runs the client's sockets as links of a datagram engine: qnet's where the process has natives (macOS,
 * Linux, Android: the loop's own poller watches the descriptor, no JDK selector), the JDK engine's channels on the JDK's selector on
 * Windows or without natives. Anything else is [ClientIo.Direct]. Direct stays the default until the release's comparison decides: on
 * macOS loopback the link lane's bulk transfer slowed to 22 and 27 MiB/s in two of seven runs where Direct held 1.0 to 1.2 GiB/s.
 */
private val chosen: ClientIo =
    when (System.getProperty("socket.quic.client.io")) {
        "link" -> ClientIo.Link
        else -> ClientIo.Direct
    }

internal actual fun clientIoOfThisProcess(): ClientIo = chosen
