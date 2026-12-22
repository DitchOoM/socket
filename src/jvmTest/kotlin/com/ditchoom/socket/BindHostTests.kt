package com.ditchoom.socket

import com.ditchoom.socket.nio.NioServerSocket
import kotlinx.coroutines.runBlocking
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A server listens on the host it is given, also when the system picks its port. */
class BindHostTests {
    @Test
    fun aPortOfTheSystemsChoiceOnAGivenHostAsynchronousChannel() = listensOnTheGivenHost(ServerSocket.allocate())

    @Test
    fun aPortOfTheSystemsChoiceOnAGivenHostSelector() = listensOnTheGivenHost(NioServerSocket())

    private fun listensOnTheGivenHost(server: ServerSocket) =
        runBlocking<Unit> {
            server.bind(host = "127.0.0.1")
            try {
                Socket(InetAddress.getByName("127.0.0.1"), server.port()).close()
                assertFailsWith<ConnectException> { Socket(InetAddress.getByName("::1"), server.port()).close() }
            } finally {
                server.close()
            }
        }
}
