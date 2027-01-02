@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

/**
 * Node cannot be asked what a socket holds: `net.Socket` has setters only. So every `setKeepAlive` call is recorded on the socket it was
 * made on, and the record is read back. No-delay is the `noDelay` option of `net.connect` and of the server, which Node applies as it makes
 * the socket and keeps on the socket under an internal symbol (`kSetNoDelay`, set by the option and by `setNoDelay` alike): that is
 * read, on the TCP socket itself (under a TLS socket it is `_parent`), so what is read is what the handshake's first bytes met.
 */
internal actual fun prepareToReadTcpOptions() {
    js(
        """
        var net = require('net');
        if (!net.Socket.prototype.__heldRecording) {
            var keepAlive = net.Socket.prototype.setKeepAlive;
            net.Socket.prototype.setKeepAlive = function (on) { this.__heldKeepAlive = on === undefined ? false : !!on; return keepAlive.apply(this, arguments); };
            net.Socket.prototype.__heldRecording = true;
        }
        """,
    )
}

internal actual suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions {
    val socket = (connection.engine as NodeSocket).netSocket.asDynamic()
    return HeldTcpOptions(noDelay = tcpSocketNoDelay(socket), keepAlive = socket.__heldKeepAlive == true)
}

/** Node's own record of the no-delay a TCP socket was made with or given, read from the TCP socket under any TLS layer. */
private fun tcpSocketNoDelay(socket: dynamic): Boolean =
    js(
        """
        (function (s) {
            var raw = s._parent || s;
            var keys = Object.getOwnPropertySymbols(raw).filter(function (k) { return String(k.description) === 'kSetNoDelay'; });
            return keys.length > 0 && raw[keys[0]] === true;
        })(socket)
        """,
    ) as Boolean
