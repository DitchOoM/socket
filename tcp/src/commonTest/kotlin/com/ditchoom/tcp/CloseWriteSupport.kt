package com.ditchoom.tcp

import com.ditchoom.outcome.HalfCloseNotOnTheWire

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

/** [closeWriteIfPossible] for an engine no connection was made over. */
@kotlin.jvm.JvmName("closeWriteEngineIfPossible")
internal suspend fun TcpEngine.closeWriteIfPossible() {
    closeWrite().fold({ }, { if (it !== HalfCloseNotOnTheWire) throw AssertionError("closeWrite failed: $it") })
}
