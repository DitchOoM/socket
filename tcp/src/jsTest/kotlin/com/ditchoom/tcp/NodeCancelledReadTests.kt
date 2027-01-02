@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.read
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

/** A read cancelled between its bytes' arrival and its resumption leaves them to the next read. */
class NodeCancelledReadTests {
    @Test
    fun bytesThatArriveAsTheirReadIsCancelledAreTheNextReads() =
        runTestNoTimeSkipping {
            if (!isNodeJs) return@runTestNoTimeSkipping
            val port = CompletableDeferred<Int>()
            val server = nodeNet().createServer { socket -> socket.on("error") { _ -> } }
            server.listen(port = 0, host = "127.0.0.1") { port.complete(server.address()!!.port) }
            val client =
                TcpConnection
                    .connect(Dial("127.0.0.1", port.await()), ClientTls.Plaintext)
                    .orReturn {
                        error("no connection: $it")
                    }.engine as NodeSocket
            try {
                val reader = launch(start = CoroutineStart.UNDISPATCHED) { client.read { error("cancelled") } }
                // What the data event does, and then, before the reader is dispatched, the cancel.
                client.received(client.netSocket!!, bytesOf("abc"), 3)
                client.received(client.netSocket!!, bytesOf("def"), 3)
                reader.cancel()
                reader.join()
                assertEquals("abc", client.read { readString(3) }.orReturn { error("$it") })
                assertEquals("def", client.read { readString(3) }.orReturn { error("$it") })
            } finally {
                client.close()
                server.close {}
            }
        }
}
