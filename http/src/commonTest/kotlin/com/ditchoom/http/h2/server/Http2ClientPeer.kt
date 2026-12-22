package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.h2.client.Frame
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.sansio.testkit.MachineHarness

/**
 * The scripted HTTP/2 client on the link of one served connection: what it sends is what the server reads (frames built here, header
 * blocks hand-encoded from RFC 7541's static table and literals), and what the server wrote is read back as frames. No network, no thread
 * and no clock besides the test's.
 */
internal class Http2ClientPeer(
    private val link: MachineHarness,
) {
    /** The frames the server wrote since the last call. */
    fun frames(): List<Frame> {
        link.flush()
        val out = link.writtenBytes()
        val bytes = ByteArray(out.remaining()) { out.readByte() }
        var at = 0
        val found = ArrayList<Frame>()
        while (at + HEADER <= bytes.size) {
            val n = ((bytes[at].toInt() and 0xFF) shl 16) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or (bytes[at + 2].toInt() and 0xFF)
            val id =
                ((bytes[at + 5].toInt() and 0x7F) shl 24) or ((bytes[at + 6].toInt() and 0xFF) shl 16) or
                    ((bytes[at + 7].toInt() and 0xFF) shl 8) or (bytes[at + 8].toInt() and 0xFF)
            found.add(
                Frame(
                    bytes[at + 3].toInt() and 0xFF,
                    bytes[at + 4].toInt() and 0xFF,
                    id,
                    bytes.copyOfRange(
                        at + HEADER,
                        at + HEADER + n,
                    ),
                ),
            )
            at += HEADER + n
        }
        return found
    }

    /** The preface, our empty SETTINGS (or with [parameters]) and the acknowledgement of the server's. */
    fun hello(vararg parameters: Pair<Int, Long>) {
        val payload = ByteArray(6 * parameters.size)
        parameters.forEachIndexed { i, (id, value) ->
            payload[6 * i] = (id ushr 8).toByte()
            payload[6 * i + 1] = id.toByte()
            for (k in 0 until 4) payload[6 * i + 2 + k] = (value ushr (8 * (3 - k))).toByte()
        }
        send(PREFACE.encodeToByteArray() + frame(Http2Peer.SETTINGS, 0, 0, payload) + frame(Http2Peer.SETTINGS, Http2Peer.ACK, 0))
    }

    /** A request on [stream]: [method], `/` plus [path], and the fields; it ends the stream when [end]. */
    fun request(
        stream: Int,
        method: String = "GET",
        path: String = "/",
        vararg fields: Pair<String, String>,
        end: Boolean = false,
    ) = send(requestFrames(stream, method, path, fields, end))

    fun data(
        stream: Int,
        text: String,
        end: Boolean = false,
    ) = send(frame(Http2Peer.DATA, if (end) END_STREAM else 0, stream, text.encodeToByteArray()))

    fun windowUpdate(
        stream: Int,
        increment: Int,
    ) = send(frame(Http2Peer.WINDOW_UPDATE, 0, stream, int32(increment)))

    fun rst(
        stream: Int,
        code: Int,
    ) = send(frame(Http2Peer.RST_STREAM, 0, stream, int32(code)))

    fun finish() = link.finish()

    /** [count] DATA frames of [bytes] octets on [stream], built once, to be fed again and again with nothing allocated per feed. */
    fun prebuiltData(
        stream: Int,
        bytes: Int,
        count: Int,
    ): ReadBuffer {
        val one = frame(Http2Peer.DATA, 0, stream, ByteArray(bytes) { 'x'.code.toByte() })
        val all = BufferFactory.managed().allocate((one.size * count).bytes)
        repeat(count) { for (b in one) all.writeByte(b) }
        all.resetForRead()
        return all
    }

    /** A request with no content on [stream], built once, to be fed. */
    fun prebuiltRequest(
        stream: Int,
        method: String = "GET",
    ): ReadBuffer {
        val all = requestFrames(stream, method, "/", emptyArray(), end = true)
        return BufferFactory.managed().allocate(all.size.bytes).also {
            for (b in all) it.writeByte(b)
            it.resetForRead()
        }
    }

    /** A request with [pieces] DATA frames of [bytes] octets on [stream] (the last ends it), built once, to be fed. */
    fun prebuiltPost(
        stream: Int,
        pieces: Int,
        bytes: Int,
    ): ReadBuffer {
        var all = requestFrames(stream, "POST", "/", emptyArray(), end = false)
        repeat(pieces) {
            all += frame(Http2Peer.DATA, if (it == pieces - 1) END_STREAM else 0, stream, ByteArray(bytes) { 'x'.code.toByte() })
        }
        return BufferFactory.managed().allocate(all.size.bytes).also {
            for (b in all) it.writeByte(b)
            it.resetForRead()
        }
    }

    fun feed(frames: ReadBuffer) = link.feed(frames)

    /** Drops what the server wrote, unread, allocating nothing. */
    fun discard() = link.discardOutput()

    private fun send(bytes: ByteArray) {
        val buffer: ReadBuffer =
            BufferFactory.managed().allocate(maxOf(1, bytes.size).bytes).also {
                for (b in bytes) it.writeByte(b)
                it.resetForRead()
            }
        link.feed(buffer)
    }

    private fun requestFrames(
        stream: Int,
        method: String,
        path: String,
        fields: Array<out Pair<String, String>>,
        end: Boolean,
    ): ByteArray {
        // :method GET and POST are static table entries 2 and 3, :scheme http entry 6, :path / entry 4; the rest are literals.
        val methodBlock =
            if (method ==
                "GET"
            ) {
                byteArrayOf(0x82.toByte())
            } else if (method == "POST") {
                byteArrayOf(0x83.toByte())
            } else {
                literalName(0x02, method)
            }
        val pathBlock = if (path == "/") byteArrayOf(0x84.toByte()) else literalName(0x04, path)
        val block = methodBlock + byteArrayOf(0x86.toByte()) + pathBlock + literalName(0x01, "example.test") + literals(fields)
        return frame(Http2Peer.HEADERS, Http2Peer.END_HEADERS or if (end) END_STREAM else 0, stream, block)
    }

    companion object {
        const val END_STREAM = 0x1
        private const val HEADER = 9
        private const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

        fun int32(v: Int): ByteArray = ByteArray(4) { (v ushr (8 * (3 - it))).toByte() }

        fun frame(
            type: Int,
            flags: Int,
            stream: Int,
            payload: ByteArray = ByteArray(0),
        ): ByteArray =
            byteArrayOf(
                (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(),
                payload.size.toByte(),
                type.toByte(),
                flags.toByte(),
            ) + int32(stream) + payload

        // Literal without indexing, indexed name (RFC 7541 section 6.2.2): the name's table index, then the value, length-prefixed, no Huffman.
        private fun literalName(
            index: Int,
            value: String,
        ): ByteArray = byteArrayOf(index.toByte(), value.length.toByte()) + value.encodeToByteArray()

        private fun literals(fields: Array<out Pair<String, String>>): ByteArray {
            var out = ByteArray(0)
            for ((name, value) in fields) {
                out += byteArrayOf(0x00, name.length.toByte()) + name.encodeToByteArray() +
                    byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
            }
            return out
        }
    }
}
