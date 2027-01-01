@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class, com.ditchoom.http.InternalHttpApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.client.CountedMemory
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.client.END_STREAM
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.http.serving.withHttp2
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connect
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals

/**
 * A client that sends an HTTP/2 server frames of its own making on a network without delay, and handlers that do not read: every upload is
 * left unread until [reads], but that of stream 1, which is read as it comes.
 */
internal class UnreadUploads(
    private val test: TestScope,
    private val settings: H2ServerSettings,
    private val limits: ServerLimits,
    private val readBuffer: Long,
    config: TransportConfig = TransportConfig.Default,
    /** Octets a handler of an upload that is not read answers with, before it reads any of it. */
    private val answersFirst: Int = 0,
    /** What the handler of an upload that is not read does with it instead. */
    private val reader: (suspend Http2ServerExchange.() -> Unit)? = null,
) {
    private val memory = CountedMemory()
    private val net = FakeNetwork(test)
    private val pump = StandardTestDispatcher(test.testScheduler)
    private val config =
        net.config(
            config.withIo(config.io.withReadBufferSize(readBuffer.bytes)).withBufferFactory(memory),
        )
    private val before = CompletableDeferred<Long>()
    val reads = CompletableDeferred<Unit>()

    /** What the handler of stream 1 read. */
    var live = 0L
        private set

    /** What the other handlers read. */
    var late = 0L
        private set

    /** How many answers that go first are gone. */
    var answered = 0
        private set
    private var next = 1

    /** The memory the server's connection took from its factory and holds. */
    suspend fun held(): Long = memory.heldBytes - before.await()

    private suspend fun Http2ServerExchange.answers(): com.ditchoom.http.Responded {
        val isLive = stream.id == 1
        if (!isLive && reader != null) {
            reader.invoke(this)
            return respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty))
        }
        if (!isLive && answersFirst > 0) {
            return respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty)) {
                val answer = BufferFactory.managed().allocate(answersFirst.bytes)
                repeat(answersFirst) { answer.writeByte(1) }
                answer.resetForRead()
                write(answer).fold({ answered++ }, { throw AssertionError("$it") })
                reads(isLive)
            }
        }
        if (!isLive) reads.await()
        reads(isLive)
        return respond(ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty))
    }

    private suspend fun Http2ServerExchange.reads(isLive: Boolean) {
        request.body
            .readEach {
                if (isLive) live += remaining else late += remaining
                skip()
            }.let { }
    }

    suspend fun connected(use: suspend UnreadUploads.(TcpConnection) -> Unit) {
        val options =
            HttpServerOptions.Default
                .withWaits(ServerWaits.Default.withIdle(Deadline.UntilClosed))
                .withLimits(limits)
                .withHttp2(settings)
                .withDispatcher(pump)
        net.host("server.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = config) {
                        serve {
                            ConnectionScope(test.backgroundScope, config)
                                .serveHttp2(transport(config), options) { answers() }
                                .let { }
                        }
                    }.let { }
            }
        }
        test.runCurrent()
        val client =
            net
                .connect(
                    Dial("server.test", 80),
                    ClientTls.Plaintext,
                    config = net.config(),
                ).fold({ it }, { throw AssertionError("$it") })
        test.backgroundScope.launch { client.readEach { while (remaining > 0) said.next(readByte().toInt() and 0xFF) }.let { } }
        client.sends(PREFACE.encodeToByteArray() + frame(Http2Peer.SETTINGS, 0) + frame(Http2Peer.SETTINGS, Http2Peer.ACK))
        before.complete(memory.heldBytes)
        use(client)
        client.close()
        test.runCurrent()
    }

    /** The windows as the client counts them: what it may still send, of the connection and of each stream. */
    val said = Windows()

    class Windows {
        /** The connection's begins with 65,535; a stream's counts from what SETTINGS gave it. */
        val room = hashMapOf(0 to 65_535L)
        private val head = IntArray(FRAME)
        private var at = 0
        private var left = 0
        private var increment = 0

        fun of(stream: Int): Long = room[stream] ?: 0L

        fun next(byte: Int) {
            if (left == 0) {
                head[at++] = byte
                if (at < FRAME) return
                at = 0
                left = (head[0] shl 16) or (head[1] shl 8) or head[2]
                increment = 0
                return
            }
            increment = (increment shl 8) or byte
            if (--left > 0 || head[3] != Http2Peer.WINDOW_UPDATE) return
            val stream = (head[5] shl 24) or (head[6] shl 16) or (head[7] shl 8) or head[8]
            room[stream] = of(stream) + increment
        }
    }

    /** Another upload begins: its stream. */
    suspend fun TcpConnection.upload(): Int {
        val stream = next
        next += 2
        sends(frame(Http2Peer.HEADERS, Http2Peer.END_HEADERS, stream, HEAD))
        return stream
    }

    /** The bytes leave as one write, and the server does what it does with them. */
    suspend fun TcpConnection.sends(bytes: ByteArray) {
        val buffer = BufferFactory.managed().allocate(bytes.size.bytes)
        buffer.writeBytes(bytes, 0, bytes.size)
        buffer.resetForRead()
        write(buffer).fold({ }, { throw AssertionError("$it") })
        test.runCurrent()
    }

    fun data(
        stream: Int,
        octets: Int,
    ): ByteArray = data(stream, ByteArray(octets) { 'x'.code.toByte() })

    /** [content] of [stream], its last when it [ends]. */
    fun data(
        stream: Int,
        content: ByteArray,
        ends: Boolean = false,
    ): ByteArray {
        said.room[0] = said.of(0) - content.size
        said.room[stream] = said.of(stream) - content.size
        return frame(Http2Peer.DATA, if (ends) END_STREAM else 0, stream, content)
    }

    fun reset(stream: Int): ByteArray = frame(Http2Peer.RST_STREAM, 0, stream, ByteArray(4) { if (it == 3) 8 else 0 })

    /** The client reads on: [octets] more of the answer of [stream]. */
    fun more(
        stream: Int,
        octets: Int,
    ): ByteArray {
        val by = ByteArray(4) { (octets ushr (24 - 8 * it)).toByte() }
        return frame(Http2Peer.WINDOW_UPDATE, 0, 0, by) + frame(Http2Peer.WINDOW_UPDATE, 0, stream, by)
    }

    suspend fun TcpConnection.readsAll(unread: Long) {
        reads.complete(Unit)
        test.runCurrent()
        assertEquals(unread, late, "what was held is whole")
    }

    private fun frame(
        type: Int,
        flags: Int,
        stream: Int = 0,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        val n = payload.size
        val head = byteArrayOf((n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte(), type.toByte(), flags.toByte())
        return head + ByteArray(4) { (stream ushr (24 - 8 * it)).toByte() } + payload
    }

    companion object {
        /** A frame's head. */
        const val FRAME = 9
        private const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

        /** `:method POST`, `:scheme http`, `:path /`, `:authority h`. */
        private val HEAD = byteArrayOf(0x83.toByte(), 0x86.toByte(), 0x84.toByte(), 1, 1, 'h'.code.toByte())
    }
}
