package com.ditchoom.tcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
class LoopbackEchoInstrumentedTest {
    @Test
    fun loopbackEchoRoundTrip() =
        runBlocking {
            withTimeout(10.seconds) {
                val server = PlatformTcpListener.allocate()
                val acceptedClientFlow = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val serverDone = Mutex(locked = true)
                val serverJob =
                    launch(Dispatchers.Default) {
                        acceptedClientFlow.collect { serverToClient ->
                            serverToClient.closeAfter {
                                val received =
                                    serverToClient
                                        .read(
                                            Deadline.Within(5.seconds),
                                        ) { readString() }
                                        .orReturn { error("no data: $it") }
                                serverToClient
                                    .write(
                                        Deadline.Within(5.seconds),
                                    ) { writeText(received) }
                                    .orThrow()
                            }
                            serverDone.unlock()
                            return@collect
                        }
                    }

                val port = server.port().number
                assertTrue("server port should be > 0", port > 0)

                val text = "loopback-echo-android-instrumented"
                val client =
                    TcpConnection.allocate(
                        TcpConfig.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds)),
                        NetworkBinding.DefaultRoute,
                    )
                client.open(Dial("127.0.0.1", port))
                client.write(Deadline.Within(5.seconds)) { writeText(text) }.orThrow()
                val echoed = client.read(Deadline.Within(5.seconds)) { readString() }.orReturn { error("no echo: $it") }
                assertEquals(text, echoed)

                client.close()
                serverDone.lock()
                server.close()
                serverJob.cancel()
            }
        }
}
