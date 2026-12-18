package com.ditchoom.quic.quiche.core.ready

/**
 * `socket.quic.client.io=link` runs the client's sockets as links of the JDK engine on the JDK's selector; anything else is
 * [ClientIo.Direct]. Direct stays the default until the release's comparison decides: the JDK's selector boxes a descriptor
 * above 127 per wakeup (`KQueueSelectorImpl.processEvents`, `Integer.valueOf`), which the loop's allocation gates count.
 */
private val chosen: ClientIo =
    when (System.getProperty("socket.quic.client.io")) {
        "link" -> ClientIo.Link
        else -> ClientIo.Direct
    }

internal actual fun clientIoOfThisProcess(): ClientIo = chosen
