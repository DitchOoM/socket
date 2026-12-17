@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.FakeClientSocket
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.SocketNetwork
import com.ditchoom.transport.Tcp
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** A connect cancelled as its dial returns closes the socket it connected: the caller never gets it, so nobody else could. */
class CancelledAsTheDialReturnsTests {
    private class OpensThenCancels(
        val socket: FakeClientSocket,
        private val caller: () -> Job,
    ) : ClientToServerSocket,
        ClientSocket by socket {
        override suspend fun open(
            port: Int,
            hostname: String?,
        ) {
            caller().cancel()
        }
    }

    private fun closesWhatItConnected(observe: (TransportConfig) -> TransportConfig) =
        runTest {
            val socket = FakeClientSocket()
            lateinit var caller: Job
            val network =
                object : SocketNetwork {
                    override fun allocateClient(config: TransportConfig): ClientToServerSocket = OpensThenCancels(socket) { caller }

                    override fun allocateServer(config: TransportConfig): ServerSocket = error("no server here")
                }
            val config = observe(TransportConfig.Default.withNetwork(network))
            launch {
                caller = currentCoroutineContext().job
                // A caller that was given the socket closes it, as every caller must.
                ClientSocket.connect("example.test", 7000, config).fold({ it.close() }) { }
            }.join()
            assertTrue(!socket.isOpen, "the connected socket was dropped open")
        }

    @Test
    fun withNoObserver() = closesWhatItConnected { it }

    @Test
    fun withAnObserver() = closesWhatItConnected { it.observe(Tcp.Info, Observer { }) }
}
