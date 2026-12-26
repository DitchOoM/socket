package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import platform.posix.F_GETFL
import platform.posix.O_NONBLOCK
import platform.posix.fcntl
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A descriptor `accept` hands over is blocking. The reads and writes of an accepted plain connection run on io_uring (and its
 * direct `MSG_DONTWAIT` calls), which treat a blocking descriptor as a different case than a client's: so the accepted one is made
 * non-blocking, as the client's connect and the TLS accept path make theirs.
 */
class LinuxAcceptedDescriptorModeTests {
    @Test
    fun aPlainAcceptedConnectionsDescriptorIsNonBlocking() = LinuxEngine.entries.forEach { isNonBlocking(it) }

    private fun isNonBlocking(engine: LinuxEngine) =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val server = engine.listener(TcpConfig.client(TransportConfig.Default.leaked()))
            val accepted = server.bindLoopback()
            val seen = CompletableDeferred<Boolean>()
            val collecting =
                CoroutineScope(Dispatchers.Default).launch {
                    accepted.collect { socket ->
                        val flags = socket.askDescriptor { fd -> fcntl(fd, F_GETFL, 0) }
                        seen.complete(flags >= 0 && (flags and O_NONBLOCK) != 0)
                        socket.close()
                    }
                }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked())
            try {
                client.open(Dial("127.0.0.1", server.port()))
                assertTrue(withTimeout(10.seconds) { seen.await() }, "the accepted plain connection's descriptor must be O_NONBLOCK")
            } finally {
                collecting.cancel()
                client.close()
                server.close()
            }
        }
}
