package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.NettyQuicEchoServer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Netty server that other tests move a client against must not lose a client's burst at its own socket. */
class NettyQuicEchoServerTests {
    @Test
    fun theServersSocketHoldsAtLeastAMebibyteOfAClientsBurst() {
        NettyQuicEchoServer(certificate("cert.crt"), certificate("cert.key"), "test", 2L).use { server ->
            assertTrue(
                server.receiveBufferBytes >= 1024 * 1024,
                "the server's socket receives into ${server.receiveBufferBytes} B: a burst past that is dropped, and a dropped " +
                    "PATH_RESPONSE leaves the server's path validation open for good",
            )
        }
    }

    private fun certificate(name: String): File =
        File(assertNotNull(this::class.java.classLoader.getResource("certs/$name"), "certs/$name is not on the test classpath").toURI())
}
