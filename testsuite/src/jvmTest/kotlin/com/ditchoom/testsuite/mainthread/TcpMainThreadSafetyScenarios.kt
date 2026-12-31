package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connectTcp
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
            val server =
                TcpListener.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext).orReturn {
                    error("not bound: $it")
                }
            assertOnMainLike("TcpListener.bind")
            val served = CompletableDeferred<Unit>()
            val echo =
                launch {
                    server.serve {
                        assertOnMainLike("accept")
                        val request = read { readString() }.orReturn { error("no request: $it") }
                        write { writeText("echo:$request") }.getOrElse { error("not written: $it") }
                        served.complete(Unit)
                    }
                }
            connectTcp(Dial("localhost", server.port), ClientTls.Plaintext) {
                val socket = this
                assertOnMainLike("TcpConnection.connect")
                socket.write { writeText("hello") }.getOrElse { error("not written: $it") }
                assertEquals("echo:hello", socket.read { readString() }.orReturn { error("no reply: $it") })
                assertOnMainLike("read")
            }.orReturn { error("no connection: $it") }
            assertOnMainLike("close")
            served.await()
            echo.cancelAndJoin()
            server.stopAccepting()
            assertOnMainLike("PlatformTcpListener.close")
        }
}

class TcpMainThreadSafetyTest : TcpMainThreadSafetyScenarios()
