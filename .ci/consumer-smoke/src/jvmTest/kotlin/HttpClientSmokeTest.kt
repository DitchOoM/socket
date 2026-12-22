package consumer.smoke

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/**
 * The call an app makes first, against the PUBLISHED artifacts: [Smoke.httpGet] makes the public HTTP client and reads one answer as text
 * from a plain HTTP/1.1 server on this host (a JDK socket, so nothing but the published client is under test). It proves the client's
 * artifacts resolve, load and complete a call, which a compile of the same lines does not.
 */
class HttpClientSmokeTest {
    @Test
    fun theHttpClientMakesOneCallAndDecodesTheAnswerAsText() =
        runTest {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val answered =
                    thread(isDaemon = true) {
                        server.accept().use { peer ->
                            val input = peer.getInputStream()
                            val seen = StringBuilder()
                            while (!seen.endsWith("\r\n\r\n")) {
                                val b = input.read()
                                if (b < 0) break
                                seen.append(b.toChar())
                            }
                            peer.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                                flush()
                            }
                        }
                    }
                val text = withContext(Dispatchers.Default) { Smoke.httpGet("http://127.0.0.1:${server.localPort}/") }
                answered.join()
                assertEquals("ok", text)
            }
        }
}
