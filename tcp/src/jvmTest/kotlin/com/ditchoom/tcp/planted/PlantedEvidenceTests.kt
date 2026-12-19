@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp.planted

import com.ditchoom.address.Dial
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.*
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.fail

class PlantedEvidenceTests {
    private suspend fun echoOnce(socket: TcpConnection) {
        val text = socket.read(TextCodec) { text: String -> text }.orReturn { return }
        socket.write(text, TextCodec).orReturn { return }
    }

    @Test
    fun plantedTcpFailureWithConnections() {
        runBlocking {
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            try {
                coroutineScope {
                    val serving = launch { server.serve { echoOnce(this) } }
                    connectTcp(Dial("127.0.0.1", server.port.number), TransportConfig.Default.leaked()) {
                        write("hello", TextCodec).orReturn { fail("not sent: $it") }
                        read(TextCodec) { text: String -> text }.orReturn { fail("not read: $it") }
                    }.orReturn { fail("not connected: $it") }
                    serving.cancelAndJoin()
                }
            } finally {
                server.stopAccepting()
            }
        }
        fail("planted: a failing tcp test")
    }
}
