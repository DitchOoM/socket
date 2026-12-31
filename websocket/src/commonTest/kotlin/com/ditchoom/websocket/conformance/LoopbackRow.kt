@file:OptIn(InternalSocketApi::class)

package com.ditchoom.websocket.conformance

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Limits
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.websocket.PerMessageDeflate
import com.ditchoom.websocket.WebSocket
import com.ditchoom.websocket.WsCloseCode
import com.ditchoom.websocket.WsRequest
import com.ditchoom.websocket.buffer
import com.ditchoom.websocket.switching
import com.ditchoom.websocket.toBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.sansio.testkit.conformance.Step as KitStep

/**
 * Autobahn rows over a real loopback TCP connection: the same rows and the same judge ([judge]) as the in-process tables, with the
 * module's public client (`WebSocket.connect` over `TcpConnection.transport`) on one end and, on the other, a small scripted peer that
 * does what the fuzzingserver does: the HTTP upgrade, then the row's bytes, then (as the case says) the close, judging what comes back.
 * What the in-process tables cannot show is here: the real socket, its reads and writes cut where the system cuts them, a 16 MiB
 * message through the platform's buffers.
 *
 * Every wait is bounded and waits for a fact (the client's echo, its close, the end of the connection), never for a time to pass; a
 * bound that passes only ends the row, which the judge then finds wrong.
 */
internal class LoopbackRow(
    private val row: AutobahnRow,
) {
    private val watch = ClientWatch(row)
    private val chunks = Channel<ByteArray?>(Channel.UNLIMITED)
    private var ended = false
    private var serverClosed = false
    private var serverClosedFirst = false

    private fun take(chunk: ByteArray?) {
        if (chunk == null) ended = true else watch.feed(chunk)
    }

    private fun drainNow() {
        while (true) take(chunks.tryReceive().getOrNull() ?: break)
    }

    /**
     * Waits, for at most [bound], until [condition] holds of what the client has written. The bytes it wrote are put into [watch] here and
     * nowhere else (the connection's reader only hands them over), so [condition] reads a state nobody changes meanwhile.
     */
    private suspend fun until(
        bound: Duration,
        condition: () -> Boolean,
    ): Boolean =
        withTimeoutOrNull(bound) {
            while (true) {
                drainNow()
                if (condition()) return@withTimeoutOrNull true
                if (ended) return@withTimeoutOrNull false
                take(chunks.receive())
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } == true

    private fun open() = !serverClosed && watch.clientClose == null && !ended

    /** Plays the row against a fresh client on a fresh loopback listener and returns what the judge makes of it. */
    suspend fun play(scope: CoroutineScope): Behavior {
        val listener =
            TcpListener.bind(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), ServerTls.Plaintext).orReturn {
                error("loopback not bound: $it")
            }
        val done = CompletableDeferred<Behavior>()
        val serving =
            scope.launch(Dispatchers.Default) {
                try {
                    listener.serve {
                        // a throw out of the handler resets the connection and is told to no one: tell the row
                        try {
                            done.complete(serve(this))
                        } catch (thrown: Throwable) {
                            done.completeExceptionally(thrown)
                        }
                    }
                } catch (thrown: Throwable) {
                    done.completeExceptionally(thrown)
                }
            }
        val client =
            scope.launch(Dispatchers.Default) {
                val transport =
                    TcpConnection.transport(Dial(LOOPBACK, listener.port), ClientTls.Plaintext, config = TransportConfig.Default)
                var request = WsRequest("$LOOPBACK:${listener.port.number}", "/")
                if (row.deflate != null) request = request.withCompression(PerMessageDeflate.Default)
                val end =
                    WebSocket.connect(transport, request, WsCloseCode.Decoder, Limits.Default) { ws ->
                        ws.readEach { m -> ws.send(m.bytes, m.kind).fold({}, {}) }
                    }
                println("loopback ${row.id.text}: client ended $end")
            }
        try {
            return withTimeoutOrNull(ROW_LIMIT) { done.await() } ?: error("row ${row.id.text} did not end in $ROW_LIMIT")
        } finally {
            client.cancel()
            listener.stopAccepting()
            serving.cancel()
        }
    }

    private suspend fun serve(peer: TcpConnection): Behavior {
        val request = StringBuilder()
        while (!request.endsWith("\r\n\r\n")) {
            val more = peer.read(Deadline.Within(READ_LIMIT)) { readString() }.orReturn { error("no upgrade request: $it") }
            request.append(more)
        }
        val extension = row.deflate?.let { "Sec-WebSocket-Extensions: ${it.response}\r\n" } ?: ""
        peer.write(switching(request.toString(), extension).encodeToByteArray().buffer()).orReturn { error("101 not sent: $it") }
        val reader =
            CoroutineScope(Dispatchers.Default).launch {
                while (true) {
                    var bytes: ByteArray? = null
                    peer.read(Deadline.Within(READ_LIMIT)) { copy().toBytes() }.fold({ bytes = it }, {})
                    chunks.send(bytes ?: break)
                }
                chunks.send(null)
            }
        try {
            script(peer)
        } finally {
            reader.cancel()
        }
        drainNow()
        return judge(row, Observed(watch.events.toList(), watch.clientClose, serverClosedFirst, watch.compressedEchoes, watch.plainEchoes))
    }

    private suspend fun script(peer: TcpConnection) {
        val bursts = bursts(row)
        var wait = 0
        var begun = -1
        for (step in scriptOf(row, framed = false).steps) {
            when (step) {
                is KitStep.Peer -> {
                    if (begun != wait) {
                        begun = wait
                        if (bursts[wait].closing) {
                            serverClosed = true
                            if (watch.clientClose == null) serverClosedFirst = true
                        }
                    }
                    if (peer.write(step.bytes).fold({ false }, { true })) return
                }

                is KitStep.Advance -> {
                    // a compressed case writes its next message after the echo of the one before
                    val echoes = wait + 1
                    if (row.deflate != null && !until(STEP_LIMIT) { watch.events.size >= echoes || !open() }) return
                    wait++
                }

                else -> {
                    error("an Autobahn script has no $step")
                }
            }
        }
        val close = row.expect.close
        when {
            close !is CloseExpect.Required -> until(STEP_LIMIT) { ended || watch.clientClose != null }
            !close.closedByMe -> until(STEP_LIMIT) { ended || watch.clientClose != null }
            else -> until(STEP_LIMIT) { ended || watch.clientClose != null || completeEvents() }
        }
        autoClose(peer)
        if (row.tail == Tail.CloseAfter && open()) {
            serverClosed = true
            serverClosedFirst = true
            peer.write(encode(Step.Frame(8)).buffer())
        }
        // the close handshake, as the fuzzingserver ends it: the one who closed second answers, and then the server drops the connection
        until(STEP_LIMIT) { ended || watch.clientClose != null }
        if (!serverClosed && watch.clientClose != null) {
            serverClosed = true
            peer.write(encode(Step.Frame(8)).buffer())
        }
        peer.close()
    }

    private fun completeEvents() = watch.events == row.expect.ok || row.expect.nonStrict.any { watch.events == it }

    /** `Case.finishWhenDone`: once the client's events are all of what was expected, the fuzzingserver closes. */
    private suspend fun autoClose(peer: TcpConnection) {
        if (!row.autoClose || !open() || watch.events.all { it is Ev.Timeout }) return
        val close = row.expect.close as? CloseExpect.Required ?: return
        if (!close.closedByMe || !completeEvents()) return
        serverClosed = true
        serverClosedFirst = true
        val code = close.codes.first()
        peer.write(encode(Step.Frame(8, Bytes(byteArrayOf((code shr 8).toByte(), code.toByte())))).buffer())
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val STEP_LIMIT = 20.seconds
        val READ_LIMIT = 60.seconds
        val ROW_LIMIT = 120.seconds
    }
}
