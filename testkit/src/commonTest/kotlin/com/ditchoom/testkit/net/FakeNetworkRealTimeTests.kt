@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeString
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class FakeNetworkRealTimeTests {
    @Test
    fun aRealTimeWaitInsideRunTestDoesNotBreakACrossing() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default.withNetwork(net)
            val bound = CompletableDeferred<Unit>()
            net.host("echo.test") {
                launch {
                    ServerSocket.bind(9000, config) {
                        bound.complete(Unit)
                        serve {
                            readEach {
                                val reply = BufferFactory.Default.allocate(8.bytes)
                                reply.writeString("pong")
                                reply.resetForRead()
                                write(reply)
                            }
                        }
                    }
                }
            }
            bound.await()
            net.path(oneWay = 5.milliseconds, faults = com.ditchoom.testkit.fault.FaultSchedule.CLEAN)
            // A real wait leaves the test scheduler idle, so it runs the background's far timer: the virtual clock passes what a Duration holds.
            backgroundScope.launch { delay(FAR_TIMER_MILLIS) }
            withContext(Dispatchers.Default) { delay(20.milliseconds) }
            val answer =
                ClientSocket
                    .connect("echo.test", 9000, config) {
                        val ping = BufferFactory.Default.allocate(8.bytes)
                        ping.writeString("ping")
                        ping.resetForRead()
                        write(ping)
                        var text = ""
                        read(atLeast = 4) { text = readString(4) }
                        text
                    }.fold({ it }, { error("not connected: $it") })
            assertEquals("pong", answer)
        }
}

/** Past what a `Duration` holds in milliseconds (about 4.6e18), so the virtual clock reads INFINITE, yet short of a Long's end. */
private const val FAR_TIMER_MILLIS = 5_000_000_000_000_000_000L
