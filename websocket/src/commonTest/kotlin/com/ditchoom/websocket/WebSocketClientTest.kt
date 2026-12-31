package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WebSocketClientTest {
    private val request = WsRequest("example.com", "/echo")

    /** A link that dies inside the transport, as the old read loop did on an OOM. */
    private class Throwing(
        override val clock: Clock,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()

        override suspend fun run(session: Driven): Failure = throw IllegalStateException("read loop died")
    }

    /** B2: the old client's receive() hung forever after its read loop failed. Here it ends, typed. */
    @Test
    fun b2ReceiveEndsWhenTheTransportThrows() =
        runTest {
            val result =
                WebSocket.connect(Throwing(VirtualClock()), request) { ws ->
                    // Virtual time: a hang fails here at once instead of stalling the run.
                    val r = withTimeout(60.seconds) { ws.read { it.text() } }
                    val s = ws.send("late")
                    r to s
                }
            val (received, sent) = result
            val end = received.fold({ error("received $it") }, { it })
            val threw = assertIs<End.Threw>(end, "$end")
            assertEquals("read loop died", threw.cause.message)
            assertIs<End.Threw>(sent.fold({ error("sent") }, { it }), "a send after the end gets the same end")
        }

    @Test
    fun echoThenCloseInOrder() =
        runTest(UnconfinedTestDispatcher()) {
            val clock = VirtualClock()
            val transport = VirtualTransport(clock)
            val run =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        assertEquals(Outcome.Ok, ws.send("hello"))
                        val echoed = ws.read { it.text() }
                        val text = echoed.fold({ it }, { error("ended: $it") })
                        text to ws.closeEnd(SendableCloseCode.Normal, "done")
                    }
                }
            val h = transport.open()
            val req = h.written()
            assertTrue(req.startsWith("GET /echo HTTP/1.1"), req)
            h.feed(switching(req))
            h.room(1 shl 16)
            val sent = parseClientFrames(h.writtenBytes().toBytes())
            assertEquals(listOf("hello"), sent.map { it.payload.decodeToString() })
            assertEquals(1, sent.single().opcode)
            h.feed(serverFrame(1, "hello".encodeToByteArray()).buffer())
            h.room(1 shl 16)
            val close = parseClientFrames(h.writtenBytes().toBytes()).single()
            assertEquals(8, close.opcode)
            h.feed(serverFrame(8, closePayload(1000)).buffer())
            h.finish()
            val (text, end) = run.await()
            assertEquals("hello", text)
            assertIs<End.WeClosed>(end, "$end")
            assertEquals(WsCloseCode.Normal, end.code)
        }
}
