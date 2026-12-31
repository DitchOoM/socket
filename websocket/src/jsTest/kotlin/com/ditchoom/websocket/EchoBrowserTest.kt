@file:OptIn(DelicateCoroutinesApi::class, ExperimentalJsStatic::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.js.ExperimentalJsStatic
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * The browser's own WebSocket against a real server the Karma config starts on a free port (`karma.config.d`): the
 * transport, the client and the bounds with the platform's behaviour, not a script of it.
 */
class EchoBrowserTest {
    private val port: Int = js("window.__karma__.config.wsPort") as Int

    private fun request(path: String) = WsRequest("127.0.0.1:$port", path)

    /** Real time and real I/O: a virtual-time test scheduler would run a timeout before the network answered. */
    private fun page(block: suspend () -> Unit): Promise<Unit> = GlobalScope.promise { withTimeout(30_000) { block() } }

    private fun bufferOf(bytes: ByteArray): ReadBuffer {
        val b = BufferFactory.Default.allocate(bytes.size.bytes)
        b.writeBytes(bytes, 0, bytes.size)
        b.resetForRead()
        return b
    }

    private fun bytesOf(buffer: ReadBuffer): ByteArray = ByteArray(buffer.remaining()) { buffer.readByte() }

    @Test
    fun textEchoesAsText() =
        page {
            WebSocket.connect(request("/echo"), WsScheme.Plain, BufferFactory.Default) { ws ->
                ws.send("héllo ✓ 😀")
                val (kind, text) = ws.read { it.kind to it.text() }.message()
                assertEquals(WsKind.Text, kind)
                assertEquals("héllo ✓ 😀", text)
            }
        }

    @Test
    fun binaryEchoesAsBinary() =
        page {
            val payload = ByteArray(256) { it.toByte() }
            WebSocket.connect(request("/echo"), WsScheme.Plain, BufferFactory.Default) { ws ->
                ws.send(bufferOf(payload), WsKind.Binary)
                val (kind, bytes) = ws.read { it.kind to bytesOf(it.bytes) }.message()
                assertEquals(WsKind.Binary, kind)
                assertContentEquals(payload, bytes)
            }
        }

    @Test
    fun aLargeMessageEchoesWhole() =
        page {
            val payload = ByteArray(5 shl 20) { (it * 31).toByte() }
            WebSocket.connect(request("/echo"), WsScheme.Plain, BufferFactory.Default) { ws ->
                ws.send(bufferOf(payload), WsKind.Binary)
                val bytes = ws.read { bytesOf(it.bytes) }.message()
                assertContentEquals(payload, bytes)
            }
        }

    @Test
    fun ourCloseCodeAndReasonReachTheServerAndTheEndIsWeClosed() =
        page {
            val end =
                WebSocket.connect(request("/echo"), WsScheme.Plain, BufferFactory.Default) { ws ->
                    ws.closeEnd((SendableCloseCode.of(4000) as SendableCloseCode.Made.Ok).code, "because")
                }
            val closed = assertIs<End.WeClosed>(end, "$end")
            assertEquals(4000L, (closed.code as WireCode).wire)
            // The server kept what the close frame carried: read it back on the next connection.
            WebSocket.connect(request("/last-close"), WsScheme.Plain, BufferFactory.Default) { ws ->
                assertEquals("4000:because", ws.read { it.text() }.message())
            }
        }

    @Test
    fun aServerCloseEndsTheStreamWithItsCodeAndReason() =
        page {
            WebSocket.connect(request("/close"), WsScheme.Plain, BufferFactory.Default) { ws ->
                val end = ws.read { it.text() }.ended()
                val closed = assertIs<End.PeerClosed>(end, "$end")
                assertEquals(4001L, (closed.code as WireCode).wire)
                assertEquals("Text(bye)", closed.reason.toString())
            }
        }

    @Test
    fun theOfferedSubprotocolIsTheOneTheServerAnswers() =
        page {
            WebSocket.connect(request("/protocol").withSubprotocol(Subprotocol.Mqtt), WsScheme.Plain, BufferFactory.Default) { ws ->
                assertEquals("mqtt", ws.read { it.text() }.message())
            }
        }

    @Test
    fun aCodeThePlatformCannotSendIsRefusedAtTheCall() =
        page {
            WebSocket.connect(request("/echo"), WsScheme.Plain, BufferFactory.Default) { ws ->
                assertEquals(1001, assertIs<WsClose.NotSendableHere>(ws.close(SendableCloseCode.GoingAway, CloseReason.None)).code.raw)
            }
        }

    @Test
    fun heldBytesPastTheBoundEndTheLinkWithOverrun() =
        page {
            val limits = Limits.Default.withMaxHeldBytes((4L shl 20).bytes)
            WebSocket.connect(request("/flood"), WsScheme.Plain, BufferFactory.Default, WsCloseCode.Decoder, limits) { ws ->
                ws.send("go")
                // The server pushes 64 MiB in 1 MiB messages; nothing is received yet, so every one is held.
                delay(1_500)
                var held = 0
                val end = ws.readEach { held += it.bytes.remaining() }
                val overrun = assertIs<End.Overrun>(end, "$end")
                assertEquals(Limit.HeldBytes, overrun.which)
                assertEquals(4L shl 20, overrun.bound)
                assertEquals(4 shl 20, held, "the messages inside the bound are delivered first")
            }
        }

    @Test
    fun aServerThatCannotBeReachedIsADialFailure() =
        page {
            // Port 1 on loopback: nothing listens.
            val session = Session(OneMachine(Packets(emptyList())), Limits.Default, Reconnect.Never)
            val closed = session.runOn(WebSocket.transport(WsRequest("127.0.0.1:1", "/"), WsScheme.Plain, BufferFactory.Default))
            assertEquals(WsDialFailure.Refused, closed.last)
        }

    @Test
    fun aMachineOnTheBrowserTransportSendsEachCutAsOneMessageAndGetsTheEchoWhole() =
        page {
            val packets = Packets(listOf(byteArrayOf(0x10, 0x01), byteArrayOf(0x20, 0x02, 0x00)))
            val session = Session(OneMachine(packets), Limits.Default, Reconnect.Never)
            val request = request("/echo").withCloseWithin(500.milliseconds)
            val run = GlobalScope.async { session.runOn(WebSocket.transport(request, WsScheme.Plain, BufferFactory.Default)) }
            while (packets.received.size < 2) delay(10)
            assertEquals(listOf(listOf<Byte>(0x10, 0x01), listOf<Byte>(0x20, 0x02, 0x00)), packets.received.map { it.toList() })
            session.close(request.closeWithin, com.ditchoom.outcome.EndCode.None)
            run.await()
        }
}
