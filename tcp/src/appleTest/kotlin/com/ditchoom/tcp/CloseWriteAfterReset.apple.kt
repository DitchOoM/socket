package com.ditchoom.tcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** Network.framework moves the connection to failed on the reset, after which it is no longer open. */
internal actual suspend fun awaitResetLanded(
    client: TcpConnection,
    clientPort: Int,
) {
    withTimeout(30.seconds) { while (client.isOpen) delay(1) }
}
