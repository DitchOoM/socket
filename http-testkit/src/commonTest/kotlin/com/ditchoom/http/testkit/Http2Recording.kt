@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.AnsweredBy
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpCalls
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.sansio.Origin as RecordedOrigin

const val H2_ADDRESS = "h2.shop.test:8443"

private const val HEADERS = 0x1
private const val DATA = 0x0
private const val SETTINGS = 0x4
private const val ACK = 0x1
private const val END_HEADERS = 0x4
private const val END_STREAM = 0x1

private fun bytes(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }

private fun int32(v: Long): ByteArray =
    bytes(
        (v ushr 24).toInt() and 0xFF,
        (v ushr 16).toInt() and 0xFF,
        (v ushr 8).toInt() and 0xFF,
        v.toInt() and 0xFF,
    )

private fun frame(
    type: Int,
    flags: Int,
    stream: Int,
    payload: ByteArray = ByteArray(0),
): ByteArray {
    val n = payload.size
    return bytes(n ushr 16 and 0xFF, n ushr 8 and 0xFF, n and 0xFF, type, flags) + int32(stream.toLong()) + payload
}

private val serverHello: ByteArray = frame(SETTINGS, 0, 0) + frame(SETTINGS, ACK, 0)

/** An HPACK literal field without indexing, new name, raw strings. */
private fun literal(
    name: String,
    value: String,
): ByteArray {
    val n = name.encodeToByteArray()
    val v = value.encodeToByteArray()
    return bytes(0x00, n.size) + n + bytes(v.size) + v
}

private val status200: ByteArray = bytes(0x88)

private fun headersFrame(
    stream: Int,
    vararg block: ByteArray,
): ByteArray = frame(HEADERS, END_HEADERS, stream, block.fold(ByteArray(0)) { a, b -> a + b })

private fun dataFrame(
    stream: Int,
    text: String,
): ByteArray = frame(DATA, END_STREAM, stream, text.encodeToByteArray())

private fun buffer(b: ByteArray): ReadBuffer {
    val buf = BufferFactory.managed().allocate(maxOf(1, b.size).bytes)
    for (x in b) buf.writeByte(x)
    buf.resetForRead()
    return buf
}

private fun getHead(path: String): RequestHead {
    val fields = FieldList(BufferFactory.managed())
    fields.add(FieldName("host"), "h2.shop.test:8443")
    return RequestHead(Method.Get, RequestTarget(path), HttpVersion.Http11, fields)
}

/**
 * A real HTTP/2 client connection to [H2_ADDRESS] saved as a file: `GET /items/7` answered `200 hello` (its `x-note` field `hi`) on stream 1,
 * then `GET /items/8` answered `200 world` on stream 3, each after the time the script gives.
 */
fun recordedHttp2File(note: String = "hi"): PlatformBuffer {
    val memory = BufferFactory.managed()
    val clock = VirtualClock()
    val transport = VirtualTransport(clock, memory)
    val recorder = Recorder(2.MiB, WhenFull.Stop)
    transport.replaying = Replaying.of(recorder, clock, memory)
    lateinit var client: H2Client
    val answered = ArrayList<String>()
    lateinit var session: Session
    session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = H2Client(H2Settings.Default, Scheme.Http, BufferFactory.managed()).also { client = it }

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default,
            Reconnect.Never,
        )

    class Get(
        private val head: RequestHead,
    ) : Op() {
        var seq: Seq = Seq(-1)

        override fun run(now: Nanos) {
            val _ =
                client.send(
                    head,
                    MessageContent.None,
                    AnsweredBy<ReceivedHead> {
                        answered += it
                        val _ = session.settle(seq, OpResult(0))
                    },
                )
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = HttpCalls.describe(into, "h2.send", head)
    }

    fun call(path: String) {
        val get = Get(getHead(path))
        session.reserve(get, { error("full") }, { error("ended") }) { place ->
            get.seq = place
            val _ = session.submit(place)
        }
    }

    val run = session.startOn(transport)
    val link = transport.open()
    transport.advance(1_000)
    link.feed(buffer(serverHello))
    call("/items/7")
    transport.advance(30_000_000)
    link.feed(buffer(headersFrame(1, status200, literal("x-note", note))))
    transport.advance(500)
    link.feed(buffer(dataFrame(1, "hello")))
    transport.advance(500)
    call("/items/8")
    transport.advance(10_000_000)
    link.feed(buffer(headersFrame(3, status200)))
    link.feed(buffer(dataFrame(3, "world")))
    transport.advance(500)
    check(answered.size == 2) { "$answered" }
    session.close(1.seconds, EndCode.None)
    link.finish()
    check(run.isOver)
    val recording = recorder.recording()
    val sessions = LinkedHashSet<String>()
    for (r in recording.all) (r.fact as? ReplayFact)?.let { sessions += it.at.name }
    val connections =
        Connections.of(sessions.map { RecordedConnection(Where.Session(it), Http2Protocol(memory).name, RecordedOrigin.At(H2_ADDRESS)) })
    val file = recording.encode(memory, connections, Began.Unknown, RealBytesOnCi.Allow)
    recorder.release()
    return file
}
