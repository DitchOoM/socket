package com.ditchoom.tcp

import java.net.InetAddress
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test

/**
 * The first read against a foreign TLS 1.3 server (JSSE's own) that requires a client certificate: see
 * [assertTheFirstReadSaysTheCertificateWasRefused]. The peer is JSSE's, not this library's server, so the alert on the wire is its own.
 */
class JvmRefusedClientCertificateTests {
    @Test
    fun aRefusedClientCertificateEndsTheFirstReadWithTheAlertAndNoRetryAsItIs() =
        runTestNoTimeSkipping {
            val keys = TestKeys.generate()
            val kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(keys.keyStore(), TestKeys.PASSWORD.toCharArray())
                }
            val context = SSLContext.getInstance("TLSv1.3").apply { init(kmf.keyManagers, null, null) }
            val server = context.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            server.needClientAuth = true
            val serving =
                thread(isDaemon = true) {
                    // swallowed-cause-ok: closing the server ends the loop; the client's read is what is asserted
                    runCatching {
                        while (true) {
                            server.accept().use { socket ->
                                // The handshake ends in the refusal: JSSE sends its alert, then closes.
                                // swallowed-cause-ok: the handshake's failure on the server's side is the refusal under test
                                runCatching { socket.getInputStream().read() }
                            }
                        }
                    }
                }
            try {
                trusting(keys.chainPem) {
                    assertTheFirstReadSaysTheCertificateWasRefused(server.localPort, { TcpConnection.allocate(it) })
                }
            } finally {
                server.close()
                serving.join(5_000)
            }
        }
}
