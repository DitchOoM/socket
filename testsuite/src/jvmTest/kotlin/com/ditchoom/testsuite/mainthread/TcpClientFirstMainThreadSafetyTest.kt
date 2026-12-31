package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.connectTcp
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A process whose first socket of this library is a client's, connected on the main-like thread: nothing of the library was
 * opened before it, so whatever a first open makes (the natives, the errno table, the descriptor limit) is made by this connect
 * and must not be made on its thread. The peer is a plain JDK server on a thread of the test's own. Its own class, so its own
 * JVM (the task forks one per class).
 */
class TcpClientFirstMainThreadSafetyTest {
    @Test
    fun theFirstSocketOfTheProcessIsAClientConnect() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val echo =
            thread(name = "plain-echo") {
                // swallowed-cause-ok: a connect that failed closes the server below; the accept then ends this thread, and the test reports the connect
                runCatching { server.accept() }.getOrNull()?.use { peer ->
                    val request = ByteArray(5)
                    var read = 0
                    while (read < request.size) read += peer.getInputStream().read(request, read, request.size - read)
                    peer.getOutputStream().write("echo:".toByteArray() + request)
                    peer.getOutputStream().flush()
                }
            }
        try {
            runOnMainLike {
                connectTcp(Dial("127.0.0.1", Port(server.localPort)), ClientTls.Plaintext) {
                    assertOnMainLike("TcpConnection.connect")
                    write { writeText("hello") }.getOrElse { error("not written: $it") }
                    assertEquals("echo:hello", read { readString() }.orReturn { error("no reply: $it") })
                    assertOnMainLike("read")
                }.orReturn { error("no connection: $it") }
                assertOnMainLike("close")
            }
        } finally {
            server.close()
            echo.join()
        }
    }
}
