@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.InternalSocketApi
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
            val config = TransportConfig.Default
            val bound = CompletableDeferred<Unit>()
            net.host("echo.test") {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(9000)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        serve {
                            readEach {
                                val reply = BufferFactory.Default.allocate(8.bytes)
                                reply.writeText("pong")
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
                net
                    .connectTcp(Dial("echo.test", 9000), ClientTls.Plaintext, config = config) {
                        val ping = BufferFactory.Default.allocate(8.bytes)
                        ping.writeText("ping")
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
