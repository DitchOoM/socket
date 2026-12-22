package com.ditchoom.tcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** Node reports the reset as the socket's `error` and `close` events, after which the connection is no longer open. */
internal actual suspend fun awaitResetLanded(
    client: TcpConnection,
    clientPort: Int,
) {
    withTimeout(30.seconds) { while (client.isOpen) delay(1) }
}
