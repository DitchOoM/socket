package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

internal const val END_STREAM = 0x1

/**
 * Ends the test's connection as a real server does: the owner's graceful shutdown sends GOAWAY and waits for the server to close its
 * direction, so the scripted server closes it once it has read the GOAWAY. Without that the shutdown waits its whole 10 s limit.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.endAsTheServerDoes(
    owner: ConnectionScope,
    peer: Http2Peer,
) {
    val ending = async { owner.shutdown() }
    runCurrent()
    peer.finish()
    ending.await()
}

/** One frame the client wrote, as the scripted server read it. */
internal class Frame(
    val type: Int,
    val flags: Int,
    val stream: Int,
    val payload: ByteArray,
) {
    val endStream: Boolean get() = flags and END_STREAM != 0
    val code: Long get() = payload.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }

    fun text(): String = payload.decodeToString()

    override fun toString(): String = "Frame(type=$type, flags=$flags, stream=$stream, ${payload.size} B)"
}

/**
 * The scripted HTTP/2 server on the link of one client connection: what it sends is what the connection reads (frames built here,
 * header blocks hand-encoded as RFC 7541 literals), and what the connection wrote is read back as frames. No network, no thread and no
 * clock besides the test's.
 */
internal class Http2Peer(
    private val link: MachineHarness,
) {
    private var prefaceSkipped = false

    /** The frames the client wrote since the last call. */
    fun frames(): List<Frame> {
        link.flush().let { }
        return written()
    }

    /** As [frames], of what the client has written by itself: no turn is made for it. */
    fun written(): List<Frame> {
        val out = link.writtenBytes()
        val bytes = ByteArray(out.remaining()) { out.readByte() }
        var at = 0
        if (!prefaceSkipped && bytes.size >= PREFACE.length && bytes.copyOfRange(0, PREFACE.length).decodeToString() == PREFACE) {
            at = PREFACE.length
            prefaceSkipped = true
        }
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

    /** The server's SETTINGS (each pair is a parameter id and its value), and the acknowledgement of the client's. */
    fun hello(vararg parameters: Pair<Int, Long>) {
        val payload = ByteArray(6 * parameters.size)
        parameters.forEachIndexed { i, (id, value) ->
            payload[6 * i] = (id ushr 8).toByte()
            payload[6 * i + 1] = id.toByte()
            for (k in 0 until 4) payload[6 * i + 2 + k] = (value ushr (8 * (3 - k))).toByte()
        }
        send(frame(SETTINGS, 0, 0, payload) + frame(SETTINGS, ACK, 0))
    }

    /** A final response head: `:status` and [fields], ending the stream when [end]. */
    fun head(
        stream: Int,
        status: Int = 200,
        vararg fields: Pair<String, String>,
        end: Boolean = false,
    ) = send(frame(HEADERS, END_HEADERS or if (end) END_STREAM else 0, stream, statusBlock(status) + block(fields)))

    /** An interim head (1xx). */
    fun interim(
        stream: Int,
        status: Int,
        vararg fields: Pair<String, String>,
    ) = head(stream, status, *fields)

    fun data(
        stream: Int,
        text: String,
        end: Boolean = false,
    ) = send(frame(DATA, if (end) END_STREAM else 0, stream, text.encodeToByteArray()))

    fun data(
        stream: Int,
        bytes: Int,
        end: Boolean = false,
    ) = send(frame(DATA, if (end) END_STREAM else 0, stream, ByteArray(bytes) { 'x'.code.toByte() }))

    /** [bytes] in as many frames as they take. */
    fun data(
        stream: Int,
        bytes: ByteArray,
    ) {
        for (at in bytes.indices step MAX_FRAME) {
            send(frame(DATA, 0, stream, bytes.copyOfRange(at, minOf(at + MAX_FRAME, bytes.size))))
        }
    }

    /** The head of a DATA frame that announces [bytes], and none of them. */
    fun dataHead(
        stream: Int,
        bytes: Int,
    ) = send(frame(DATA, 0, stream, ByteArray(bytes)).copyOf(HEADER))

    /** Trailing fields: a HEADERS with END_STREAM and no pseudo-field. */
    fun trailers(
        stream: Int,
        vararg fields: Pair<String, String>,
    ) = send(frame(HEADERS, END_HEADERS or END_STREAM, stream, block(fields)))

    fun rst(
        stream: Int,
        code: Int,
    ) = send(frame(RST_STREAM, 0, stream, int32(code)))

    fun goAway(
        lastStream: Int,
        code: Int,
    ) = send(frame(GOAWAY, 0, 0, int32(lastStream) + int32(code)))

    fun windowUpdate(
        stream: Int,
        increment: Int,
    ) = send(frame(WINDOW_UPDATE, 0, stream, int32(increment)))

    /** The acknowledgement of [ping], a PING the client wrote. */
    fun pong(ping: Frame) = send(frame(PING, ACK, 0, ping.payload))

    fun finish() = link.finish()

    /** Whether the client's link has no memory left to read into, because of what its callers hold: the test sends nothing meanwhile. */
    fun readsStarve(starved: Boolean) = link.starveReads(starved)

    /**
     * [count] frames built once, to be fed again and again ([feed]) with nothing allocated per feed: DATA of [bytes] octets on [stream]
     * when [type] is [DATA], WINDOW_UPDATE of [bytes] when it is [WINDOW_UPDATE].
     */
    fun prebuilt(
        type: Int,
        stream: Int,
        bytes: Int,
        count: Int,
    ): ReadBuffer {
        val one =
            if (type ==
                DATA
            ) {
                frame(DATA, 0, stream, ByteArray(bytes) { 'x'.code.toByte() })
            } else {
                frame(WINDOW_UPDATE, 0, stream, int32(bytes))
            }
        val all = BufferFactory.managed().allocate((one.size * count).bytes)
        repeat(count) { for (b in one) all.writeByte(b) }
        all.resetForRead()
        return all
    }

    /** A final head with `:status 200` and one DATA of [bytes] octets ending the stream, on [stream]: built once, to be fed. */
    fun response(
        stream: Int,
        bytes: Int,
    ): ReadBuffer {
        val all =
            frame(HEADERS, END_HEADERS, stream, statusBlock(200)) + frame(DATA, END_STREAM, stream, ByteArray(bytes) { 'x'.code.toByte() })
        return BufferFactory.managed().allocate(all.size.bytes).also {
            for (b in all) it.writeByte(b)
            it.resetForRead()
        }
    }

    /** Feeds [frames] (from its position; consumed), one turn. */
    fun feed(frames: ReadBuffer) = link.feed(frames)

    /** Drops what the client wrote, unread, allocating nothing. */
    fun discard() = link.discardOutput()

    private fun send(bytes: ByteArray) {
        val buffer: ReadBuffer =
            BufferFactory.managed().allocate(maxOf(1, bytes.size).bytes).also {
                for (b in bytes) it.writeByte(b)
                it.resetForRead()
            }
        link.feed(buffer)
    }

    companion object {
        const val DATA = 0x0
        const val HEADERS = 0x1
        const val RST_STREAM = 0x3
        const val SETTINGS = 0x4
        const val PING = 0x6
        const val GOAWAY = 0x7
        const val WINDOW_UPDATE = 0x8
        const val ACK = 0x1
        const val END_HEADERS = 0x4
        const val SETTINGS_MAX_CONCURRENT_STREAMS = 0x3
        const val SETTINGS_ENABLE_CONNECT_PROTOCOL = 0x8
        const val SETTINGS_INITIAL_WINDOW_SIZE = 0x4
        const val REFUSED_STREAM = 0x7
        const val CANCEL = 0x8
        const val INTERNAL_ERROR = 0x2
        const val HTTP_1_1_REQUIRED = 0xd
        private const val HEADER = 9

        /** RFC 9113 section 6.5.2: what SETTINGS_MAX_FRAME_SIZE is when nobody says otherwise. */
        private const val MAX_FRAME = 16_384
        private const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

        private fun int32(v: Int): ByteArray = ByteArray(4) { (v ushr (8 * (3 - it))).toByte() }

        private fun frame(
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

        // :status 200 is the static table's index 8 (0x88); any other is a literal without indexing, name index 8.
        private fun statusBlock(status: Int): ByteArray =
            if (status == 200) byteArrayOf(0x88.toByte()) else byteArrayOf(0x08, 3) + status.toString().encodeToByteArray()

        // Literal without indexing, new name (RFC 7541 section 6.2.2): 0x00, name, value, both length-prefixed, no Huffman.
        private fun block(fields: Array<out Pair<String, String>>): ByteArray {
            var out = ByteArray(0)
            for ((name, value) in fields) {
                out += byteArrayOf(0x00, name.length.toByte()) + name.encodeToByteArray() +
                    byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
            }
            return out
        }
    }
}
