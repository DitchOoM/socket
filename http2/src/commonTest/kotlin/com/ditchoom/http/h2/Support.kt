package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.view

// ── frames as a server writes them ─────────────────────────────────────────────────────────────────────────────────

const val DATA = 0x0
const val HEADERS = 0x1
const val PRIORITY = 0x2
const val RST_STREAM = 0x3
const val SETTINGS = 0x4
const val PUSH_PROMISE = 0x5
const val PING = 0x6
const val GOAWAY = 0x7
const val WINDOW_UPDATE = 0x8
const val CONTINUATION = 0x9

const val END_STREAM = 0x1
const val ACK = 0x1
const val END_HEADERS = 0x4
const val PADDED = 0x8
const val PRIORITY_FLAG = 0x20

fun bytes(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }

fun ascii(text: String): ByteArray = text.encodeToByteArray()

fun int32(v: Long): ByteArray =
    bytes(
        (v ushr 24).toInt() and 0xFF,
        (v ushr 16).toInt() and 0xFF,
        (v ushr 8).toInt() and 0xFF,
        v.toInt() and 0xFF,
    )

fun frame(
    type: Int,
    flags: Int,
    stream: Int,
    payload: ByteArray = ByteArray(0),
): ByteArray {
    val n = payload.size
    return bytes(n ushr 16 and 0xFF, n ushr 8 and 0xFF, n and 0xFF, type, flags) + int32(stream.toLong()) + payload
}

fun settings(vararg pairs: Pair<Int, Long>): ByteArray {
    var p = ByteArray(0)
    for ((id, v) in pairs) p += bytes(id ushr 8, id and 0xFF) + int32(v)
    return frame(SETTINGS, 0, 0, p)
}

val settingsAck: ByteArray = frame(SETTINGS, ACK, 0)

/** The server's preface and its ACK of ours: what every test starts with. */
val serverHello: ByteArray = settings() + settingsAck

/** An HPACK literal field without indexing, new name, raw strings. */
fun literal(
    name: String,
    value: String,
): ByteArray {
    val n = ascii(name)
    val v = ascii(value)
    return bytes(0x00, n.size) + n + bytes(v.size) + v
}

/** `:status` as a literal with the static name (index 8), raw string. */
fun status(code: String): ByteArray = bytes(0x08, code.length) + ascii(code)

val status200: ByteArray = bytes(0x88)

fun headers(
    stream: Int,
    flags: Int,
    vararg block: ByteArray,
): ByteArray = frame(HEADERS, flags or END_HEADERS, stream, block.fold(ByteArray(0)) { a, b -> a + b })

fun data(
    stream: Int,
    text: String,
    flags: Int = 0,
): ByteArray = frame(DATA, flags, stream, ascii(text))

fun buffer(b: ByteArray): ReadBuffer {
    val buf = BufferFactory.managed().allocate((maxOf(1, b.size)).bytes)
    for (x in b) buf.writeByte(x)
    buf.resetForRead()
    return buf
}

// ── frames as the client wrote them ────────────────────────────────────────────────────────────────────────────────

class Frame(
    val type: Int,
    val flags: Int,
    val stream: Int,
    val payload: ByteArray,
) {
    fun int(at: Int): Long =
        ((payload[at].toLong() and 0xFF) shl 24) or ((payload[at + 1].toLong() and 0xFF) shl 16) or
            ((payload[at + 2].toLong() and 0xFF) shl 8) or (payload[at + 3].toLong() and 0xFF)

    override fun toString(): String = "${typeName(type)}(s=$stream,f=$flags,n=${payload.size})"
}

fun typeName(type: Int): String =
    when (type) {
        DATA -> "DATA"
        HEADERS -> "HEADERS"
        PRIORITY -> "PRIORITY"
        RST_STREAM -> "RST_STREAM"
        SETTINGS -> "SETTINGS"
        PUSH_PROMISE -> "PUSH_PROMISE"
        PING -> "PING"
        GOAWAY -> "GOAWAY"
        WINDOW_UPDATE -> "WINDOW_UPDATE"
        CONTINUATION -> "CONTINUATION"
        else -> "TYPE$type"
    }

const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

/** Parses what the client wrote; the connection preface is checked and skipped when it leads. */
fun parseFrames(out: ReadBuffer): List<Frame> {
    val b = ByteArray(out.remaining()) { out.readByte() }
    var at = 0
    if (b.size >= PREFACE.length && b.copyOfRange(0, PREFACE.length).decodeToString() == PREFACE) at = PREFACE.length
    val frames = ArrayList<Frame>()
    while (at + 9 <= b.size) {
        val n = ((b[at].toInt() and 0xFF) shl 16) or ((b[at + 1].toInt() and 0xFF) shl 8) or (b[at + 2].toInt() and 0xFF)
        val type = b[at + 3].toInt() and 0xFF
        val flags = b[at + 4].toInt() and 0xFF
        val stream =
            ((b[at + 5].toInt() and 0x7F) shl 24) or ((b[at + 6].toInt() and 0xFF) shl 16) or
                ((b[at + 7].toInt() and 0xFF) shl 8) or (b[at + 8].toInt() and 0xFF)
        check(at + 9 + n <= b.size) { "a partial frame in the output" }
        frames.add(Frame(type, flags, stream, b.copyOfRange(at + 9, at + 9 + n)))
        at += 9 + n
    }
    check(at == b.size) { "trailing bytes in the output" }
    return frames
}

/** Decodes the client's header blocks with a decoder of its own, so the HPACK context follows the client's encoder. */
class BlockReader {
    private val decoder = HpackDecoder(4096, HeadLimits.Default, BufferFactory.managed())

    fun fields(block: ByteArray): List<Pair<String, String>> {
        val r = decoder.decode(buffer(block), 0, block.size, HpackDecoder.RAW)
        check(r == HpackDecoder.OK) { "the client's block failed to decode: $r" }
        val f = decoder.fields
        return List(f.size) { i ->
            val v = f.value(i)
            f.name(i).text to v.readText(v.remaining())
        }
    }
}

// ── the client under test ──────────────────────────────────────────────────────────────────────────────────────────

fun request(
    method: Method,
    target: String,
    vararg fields: Pair<String, String>,
): RequestHead {
    val list = FieldList(BufferFactory.managed())
    for ((n, v) in fields) list.add(FieldName(n), v)
    return RequestHead(method, RequestTarget(target), HttpVersion.Http2, list)
}

fun fieldsOf(vararg fields: Pair<String, String>): Fields {
    val list = FieldList(BufferFactory.managed())
    for ((n, v) in fields) list.add(FieldName(n), v)
    return list
}

/** Octets as Latin-1 text: field values and content may hold any octet (obs-text), not only UTF-8. */
fun latin1(b: ReadBuffer): String {
    val n = b.remaining()
    return CharArray(n) { (b.readByte().toInt() and 0xFF).toChar() }.concatToString()
}

/** Records one exchange's events as text. */
class Recorded(
    private val log: MutableList<String>,
    private val name: String,
) : ResponseEvents<ReceivedHead> {
    var end: End = End.WeFinished
    var ended = 0
    val body = StringBuilder()

    /** The final status the exchange heard, or 0 before it. */
    var finalStatus = 0

    override fun head(response: ReceivedHead) {
        if (response.status.code >= 200) finalStatus = response.status.code
        val f = response.fields
        val rendered = List(f.size) { i -> f.name(i).text + "=" + latin1(f.value(i)) }
        log.add("$name head ${response.status} $rendered")
    }

    override fun piece(content: ByteSegments) {
        val b = content.view()
        val text = latin1(b.slice())
        body.append(text)
        log.add("$name piece $text")
        content.close()
    }

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        this.end = end
        ended++
        val shown =
            if (trailers.size > 0) {
                " trailers=" + List(trailers.size) { i -> trailers.name(i).text + "=" + latin1(trailers.value(i)) }
            } else {
                ""
            }
        log.add("$name ended $end$shown")
    }
}

/** Content from pieces then trailers, offered as room allows. */
class Scripted(
    pieces: List<String>,
    private val trailers: Fields = Fields.Empty,
) : MessageContent {
    private val buffers = pieces.map { ConstantBody(buffer(ascii(it))) }
    private var next = 0
    var finished = false

    override fun writeTo(out: ContentOutlet) {
        while (next < buffers.size) {
            if (!out.offer(buffers[next])) return
            next++
        }
        if (!finished && out.finish(trailers) == Put.Taken) finished = true
    }
}

/** A client on a scripted link, past the handshake: preface written, the server's SETTINGS and ACK read. */
class Rig(
    settings: H2Settings = H2Settings.Default,
    room: Int = 1 shl 20,
    hello: ByteArray = serverHello,
    /** What the harness holds and keeps between takes: a table that runs a rig per split sizes it to its input. */
    bound: Int = 1 shl 20,
    watch: com.ditchoom.http.HttpWatch = com.ditchoom.http.HttpWatch.Off,
) {
    val client = H2Client(settings, Scheme.Http, BufferFactory.managed(), watch)
    val h = MachineHarness(client, VirtualClock(), bound, bound)
    val log = ArrayList<String>()
    val blocks = BlockReader()

    init {
        h.room(room)
        if (hello.isNotEmpty()) feed(hello)
    }

    /** The server's [b], sent after what the client had to say went out: it answers no stream it has not seen (`h.feed` alone sends it before). */
    fun feed(b: ByteArray) {
        h.flush()
        h.feed(buffer(b))
    }

    fun open(
        head: RequestHead,
        content: MessageContent = MessageContent.None,
        name: String = "s",
    ): Pair<H2Stream, Recorded> {
        val events = Recorded(log, name)
        val stream = client.send(head, content, events).fold({ it }, { error("busy") }, { error("closed") })
        return stream to events
    }

    /** What the client wrote since the last call, as frames (SETTINGS ACKs and WINDOW_UPDATEs included). */
    fun frames(): List<Frame> {
        h.flush()
        return parseFrames(h.writtenBytes())
    }

    /** The GOAWAY the client wrote, as its code, or -1. */
    fun goAwayCode(frames: List<Frame>): Long = frames.firstOrNull { it.type == GOAWAY }?.int(4) ?: -1

    fun resetCode(
        frames: List<Frame>,
        stream: Int,
    ): Long = frames.firstOrNull { it.type == RST_STREAM && it.stream == stream }?.int(0) ?: -1
}

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
