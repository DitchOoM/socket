package com.ditchoom.socket

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A server listens on the host it is given. */
class AppleBindHostTests {
    @Test
    fun theIpv4LoopbackAddress() = listensOn(host = "127.0.0.1", on = "127.0.0.1", notOn = "::1")

    @Test
    fun theIpv6LoopbackAddress() = listensOn(host = "::1", on = "::1", notOn = "127.0.0.1")

    @Test
    fun localhostIsTheIpv4Loopback() = listensOn(host = "localhost", on = "127.0.0.1", notOn = "::1")

    /** 192.0.2.0/24 is reserved for documentation, so no interface has it. */
    @Test
    fun anAddressNoInterfaceHasIsRefused() =
        runTestNoTimeSkipping {
            val server = ServerSocket.allocate()
            val error = assertFailsWith<SocketException> { server.bind(host = "192.0.2.1") }
            assertTrue(error.message.orEmpty().contains("192.0.2.1"), "the refusal names the host: ${error.message}")
        }

    private fun listensOn(
        host: String,
        on: String,
        notOn: String,
    ) = runTestNoTimeSkipping {
        val server = ServerSocket.allocate()
        val accepted = server.bind(host = host)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        scope.launch { accepted.collect { it.close() } }
        try {
            val config = TransportConfig(connectTimeout = 5.seconds)
            ClientSocket.connect(server.port(), hostname = on, config = config).close()
            assertFailsWith<SocketException>("a server on $host is not on $notOn") {
                ClientSocket.connect(server.port(), hostname = notOn, config = config).close()
            }
        } finally {
            server.close()
            scope.cancel()
        }
    }
}
