package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.edge.withEchoServer
import com.ditchoom.quic.quiche.core.udp.JdkIoMode
import com.ditchoom.quic.quiche.core.udp.LinkBatchIo
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A lane run with `-PquicheTestStack` really runs the stack it names, so a green lane cannot be the shipping stack under another
 * name: the mode is the one asked for, and under `jdk-link` an echo is carried by datagrams that went through a link.
 */
class JdkIoModeTests {
    @Test
    fun theLaneRunsTheStackItWasAskedFor() =
        recordedBlocking {
            skipOnMissingNativeLib(JdkIoModeTests::class) {
                val asked = System.getProperty("quiche.test.stack")
                val expected =
                    when (asked) {
                        "jdk-nio" -> JdkIoMode.JdkNio
                        "jdk-link" -> JdkIoMode.Link
                        null -> JdkIoMode.Shipping
                        else -> error("quiche.test.stack is jdk-nio or jdk-link, got $asked")
                    }
                assertEquals(expected, JdkIoMode.current)
                if (expected != JdkIoMode.Link) return@skipOnMissingNativeLib
                val sentBefore = LinkBatchIo.datagramsSent.get()
                val receivedBefore = LinkBatchIo.datagramsReceived.get()
                withEchoServer { port ->
                    val client =
                        coreConnect(
                            mismatch = MismatchResponse.Fail,
                            host = "127.0.0.1",
                            port = port,
                            serverName = "localhost",
                            options = coreTestOptions,
                            factory = BufferFactory.Default,
                            api = loadQuicheApi(),
                            deadline = ConnectDeadline.after(10.seconds),
                            readPolicy = Deadline.Within(10.seconds),
                            writePolicy = Deadline.Within(10.seconds),
                        )
                    val stream = client.connection.openStream()
                    val payload = ByteArray(64) { it.toByte() }
                    repeat(20) { assertContentEquals(payload, echoOver(stream, payload)) }
                    client.connection.close(QuicError.NoError)
                }
                assertTrue(LinkBatchIo.datagramsSent.get() > sentBefore, "the client's datagrams left through a link")
                assertTrue(LinkBatchIo.datagramsReceived.get() > receivedBefore, "the server's answers arrived through a link")
            }
        }
}
