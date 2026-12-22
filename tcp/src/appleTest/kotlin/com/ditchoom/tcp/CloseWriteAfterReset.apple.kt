package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * Network.framework tells of a reset only to a receive it has: one is posted, and its waiter cancelled (the receive stays in flight,
 * as after any read that gave up), so that no read is waiting for what it answers. The connection reports itself closed once the
 * receive has answered the reset.
 */
internal actual suspend fun awaitResetLanded(
    client: TcpConnection,
    clientPort: Int,
) {
    coroutineScope {
        val parked = launch(start = CoroutineStart.UNDISPATCHED) { client.read(Deadline.UntilClosed) { skip() } }
        parked.cancelAndJoin()
    }
    withTimeout(30.seconds) { while (client.isOpen) delay(1) }
}
