package com.ditchoom.tcp

import com.ditchoom.transport.TcpConnection

/**
 * Node cannot be asked what a socket holds: `net.Socket` has setters only. So every `setNoDelay` and `setKeepAlive` call is
 * recorded on the socket it was made on, and the record is read back.
 */
internal actual fun prepareToReadTcpOptions() {
    js(
        """
        var net = require('net');
        if (!net.Socket.prototype.__heldRecording) {
            var noDelay = net.Socket.prototype.setNoDelay;
            var keepAlive = net.Socket.prototype.setKeepAlive;
            net.Socket.prototype.setNoDelay = function (on) { this.__heldNoDelay = on === undefined ? true : !!on; return noDelay.apply(this, arguments); };
            net.Socket.prototype.setKeepAlive = function (on) { this.__heldKeepAlive = on === undefined ? false : !!on; return keepAlive.apply(this, arguments); };
            net.Socket.prototype.__heldRecording = true;
        }
        """,
    )
}

internal actual suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions {
    val socket = (connection as NodeSocket).netSocket.asDynamic()
    return HeldTcpOptions(noDelay = socket.__heldNoDelay == true, keepAlive = socket.__heldKeepAlive == true)
}
