package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.JsBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.MonotonicClock
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import kotlin.coroutines.resume

/**
 * The platform's `WebSocket` (the browser's, or Node's global one) as a [Transport] a protocol machine runs on directly:
 * MQTT over WebSocket runs the MQTT machine on `WebSocket.transport(request, memory)`, each cut one binary message. The platform
 * does the handshake and the framing, so there is no carrier: [request]'s host, path and [scheme] and
 * subprotocols are the URL and the subprotocols offered; its fields and compression are the platform's to decide.
 *
 * Messages keep their marks (each ends in `Mark.EndOfMessage`) and the platform cannot hold input back: past
 * [Limits.maxHeldBytes] queued or kept the link ends with `End.Overrun`. A close code goes out only when the platform may
 * send it (1000 and 3000 to 4999). A server that cannot be reached ends the run with [WsDialFailure].
 */
@OptIn(EngineApi::class)
public fun WebSocket.Companion.transport(
    request: WsRequest,
    scheme: WsScheme,
    memory: BufferFactory,
    codes: CodeDecoder = WsCloseCode.Decoder,
    limits: Limits = WebSocket.DefaultLimits,
): Transport = PushTransport(JsConnector(request, scheme, memory), request, codes, limits, memory, clock = MonotonicClock)

/**
 * Connects with the platform's `WebSocket`, runs [block] with the connection, then closes it in order (1000) if it is
 * still open and waits for its end. The same [WebSocket] as over a socket: messages in as a stream, `send` and `close` out.
 * Standard close codes, [WebSocket.DefaultLimits].
 */
public suspend fun <R> WebSocket.Companion.connect(
    request: WsRequest,
    scheme: WsScheme,
    memory: BufferFactory,
    block: suspend CoroutineScope.(WebSocket) -> R,
): R = connect(request, scheme, memory, WsCloseCode.Decoder, WebSocket.DefaultLimits, block)

/** As the other [connect], with the application's close codes [codes] and its [limits]. */
public suspend fun <R> WebSocket.Companion.connect(
    request: WsRequest,
    scheme: WsScheme,
    memory: BufferFactory,
    codes: CodeDecoder,
    limits: Limits,
    block: suspend CoroutineScope.(WebSocket) -> R,
): R = WsClient(transport(request, scheme, memory, codes, limits), request.closeWithin, limits, ::browserSendable).use(block)

/** A close frame the platform lets a page send: 1000, or an application's 3000 to 4999. */
private fun browserSendable(code: SendableCloseCode): Boolean = code.raw == 1000 || code.raw in 3000..4999

private enum class Dial { Dialing, Up, Done }

private class JsConnector(
    private val request: WsRequest,
    private val scheme: WsScheme,
    private val memory: BufferFactory,
) : PushConnector {
    override suspend fun open(listener: PushListener): PushOpen =
        suspendCancellableCoroutine { c ->
            val url = "${if (scheme == WsScheme.Secure) "wss" else "ws"}://${request.host}${request.path}"
            val protocols = request.subprotocols.map { it.text }.toTypedArray()
            val ws: dynamic =
                try {
                    create(url, protocols)
                } catch (e: Throwable) {
                    c.resume(PushOpen.Refused)
                    return@suspendCancellableCoroutine
                }
            ws.binaryType = "arraybuffer"
            val link = JsLink(ws)
            var dial = Dial.Dialing
            ws.onopen = { _: dynamic ->
                if (dial == Dial.Dialing) {
                    dial = Dial.Up
                    c.resume(PushOpen.Up(link)) { _, _, _ -> link.drop() }
                }
            }
            ws.onerror = { _: dynamic ->
                if (dial == Dial.Dialing) {
                    dial = Dial.Done
                    link.drop()
                    c.resume(PushOpen.Refused)
                }
            }
            ws.onclose = { e: dynamic ->
                when (dial) {
                    Dial.Dialing -> {
                        dial = Dial.Done
                        c.resume(PushOpen.Refused)
                    }

                    Dial.Up -> {
                        listener.closed(e.code as Int, e.reason as String)
                    }

                    Dial.Done -> {
                        Unit
                    }
                }
            }
            ws.onmessage = { e: dynamic ->
                val data = e.data
                if (jsTypeOf(data) == "string") {
                    listener.message(WsKind.Text, utf8Of(data as String))
                } else {
                    listener.message(WsKind.Binary, JsBuffer(Int8Array(data as ArrayBuffer)))
                }
            }
            c.invokeOnCancellation { if (dial == Dial.Dialing) link.drop() }
        }

    private fun utf8Of(text: String): ReadBuffer {
        val buffer = memory.allocate((text.length * 3).bytes)
        buffer.writeText(text, Utf8.Lenient)
        buffer.resetForRead()
        return buffer
    }

    private fun create(
        url: String,
        protocols: Array<String>,
    ): dynamic = js("(function (u, p) { return new WebSocket(u, p) })")(url, protocols)
}

private class JsLink(
    private val ws: dynamic,
) : PushLink {
    override val bufferedAmount: Long get() = (ws.bufferedAmount as Number).toLong()

    override fun send(
        kind: WsKind,
        bytes: ReadBuffer,
    ) {
        val n = bytes.remaining()
        if (kind == WsKind.Text) {
            ws.send(bytes.readText(n, Utf8.Strict))
        } else {
            ws.send(bytesOf(bytes, n))
        }
    }

    override fun close(
        code: Int,
        reason: String,
    ) {
        ws.close(code, reason)
    }

    override fun closeWithoutCode() {
        ws.close()
    }

    override fun drop() {
        ws.onopen = null
        ws.onerror = null
        ws.onclose = null
        ws.onmessage = null
        ws.close()
    }
}
