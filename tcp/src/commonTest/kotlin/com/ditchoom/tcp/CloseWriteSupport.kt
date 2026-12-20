package com.ditchoom.tcp

/** [TcpConnection.closeWrite] that must put our end on the wire: anything else fails the test. */
internal suspend fun TcpConnection.closeWriteOrFail() {
    closeWrite().fold({ }, { throw AssertionError("closeWrite failed: $it") })
}

/**
 * [TcpConnection.closeWrite] for a peer that ends its direction where the platform can: the one platform that cannot
 * ([HalfCloseNotOnTheWire], Network.framework under TLS) is let through, every other failure fails the test.
 */
internal suspend fun TcpConnection.closeWriteIfPossible() {
    closeWrite().fold({ }, { if (it !== HalfCloseNotOnTheWire) throw AssertionError("closeWrite failed: $it") })
}

/** Whether a TLS client's [TcpConnection.closeWrite] puts a FIN on the wire on this platform. */
internal enum class TlsHalfClose { OnTheWire, NotOnTheWire }
