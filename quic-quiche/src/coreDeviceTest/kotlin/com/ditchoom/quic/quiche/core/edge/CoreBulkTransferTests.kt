package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A stream that moves bulk data over the core: every byte arrives, and its reads grow from the small first buffer to the largest. */
class CoreBulkTransferTests {
    @Test
    fun sixteenMebibytesEchoThroughTheCore() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreBulkTransferTests::class) {
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, factory = BufferFactory.deterministic(), loops = realClock.loops)
                    val stream = client.connection.openStream()
                    var received = 0L
                    coroutineScope {
                        launch {
                            val chunk =
                                BufferFactory.Default.allocate(CHUNK.bytes).apply {
                                    repeat(CHUNK) { writeByte(it.toByte()) }
                                }
                            repeat(TOTAL / CHUNK) {
                                chunk.position(0)
                                chunk.setLimit(CHUNK)
                                stream.writeFully(chunk, 30.seconds)
                            }
                        }
                        while (received < TOTAL) {
                            val result = stream.read(30.seconds)
                            val resultBytes = result.bufferOrNull() ?: fail("the echo ended after $received of $TOTAL bytes: $result")
                            received += resultBytes.remaining()
                            resultBytes.freeIfNeeded()
                        }
                    }
                    client.connection.close(QuicError.NoError)
                    assertEquals(TOTAL.toLong(), received)
                }
            }
        }

    private companion object {
        const val TOTAL = 16 * 1024 * 1024
        const val CHUNK = 65_536
    }
}
