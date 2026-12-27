@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val resetNet: dynamic = js("require('net')")

/**
 * A connect the peer accepted and then reset is a connection that was made and then reset, as on every other platform: the
 * kernel reports a reset on a connect only after the peer's SYN-ACK, and Node surfaces it as `connect ECONNRESET` when the reset
 * is read before the `connect` event. The order is forced: the socket is destroyed with that very error in the turn right after it
 * was created, so the reset always comes first, whatever the loop's order of events.
 */
class NodeResetAtConnectTests {
    @Test
    fun aResetSeenBeforeTheConnectEventIsAConnectionThatWasReset() =
        runTestNoTimeSkipping {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val listening = CompletableDeferred<Unit>()
            val server: dynamic = resetNet.createServer { s: dynamic -> s.on("error") { _: dynamic -> } }
            server.listen(0, "127.0.0.1") { listening.complete(Unit) }
            listening.await()
            val port = (server.address().port as Number).toInt()
            try {
                val socket =
                    withTimeout(5.seconds) {
                        connect(
                            NodeWire.Tcp,
                            Options(port = port, host = "127.0.0.1"),
                            null,
                            emptyList(),
                            Dialed.Target(Dial("127.0.0.1", port)),
                        ) { created ->
                            val error: dynamic = js("new Error('connect ECONNRESET 127.0.0.1:1')")
                            error.code = "ECONNRESET"
                            error.syscall = "connect"
                            created.asDynamic().destroy(error)
                        }
                    }
                assertTrue(socket.resetAtConnect, "the connect failed instead of reporting a connection that was reset")
            } finally {
                server.close { }
            }
        }
}
