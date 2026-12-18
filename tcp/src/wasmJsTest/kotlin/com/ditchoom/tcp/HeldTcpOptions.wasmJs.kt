package com.ditchoom.tcp

import com.ditchoom.transport.TcpConnection

internal actual fun prepareToReadTcpOptions() = Unit

/** The browser has no sockets: nothing is accepted, and the tests that read this return before they bind. */
internal actual suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions = error("no TCP sockets in the browser")
