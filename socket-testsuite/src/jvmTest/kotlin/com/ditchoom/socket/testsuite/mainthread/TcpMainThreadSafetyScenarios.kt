package com.ditchoom.socket.testsuite.mainthread

import com.ditchoom.data.readString
import com.ditchoom.data.writeString
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.bind
import com.ditchoom.socket.connect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Plain TCP, every public step on the main-like thread: the server's bind and accept; the
 * client's connect (to `localhost`, so it resolves a name), write, read and close.
 */
abstract class TcpMainThreadSafetyScenarios {
    @Test
    fun serverBindAcceptAndClientRoundTrip() =
        runOnMainLike {
            val server = ServerSocket.bind(0, host = "localhost").orReturn { error("not bound: $it") }
            assertOnMainLike("ServerSocket.bind")
            val served = CompletableDeferred<Unit>()
            val echo =
                launch {
                    server.serve {
                        assertOnMainLike("accept")
                        val request = readString()
                        writeString("echo:$request")
                        served.complete(Unit)
                    }
                }
            ClientSocket
                .connect("localhost", server.port) {
                    val socket = this
                    assertOnMainLike("ClientSocket.connect")
                    socket.writeString("hello")
                    assertEquals("echo:hello", socket.readString())
                    assertOnMainLike("read")
                }.orReturn { error("no connection: $it") }
            assertOnMainLike("close")
            served.await()
            echo.cancelAndJoin()
            server.close()
            assertOnMainLike("ServerSocket.close")
        }
}

class TcpMainThreadSafetyTest : TcpMainThreadSafetyScenarios()
