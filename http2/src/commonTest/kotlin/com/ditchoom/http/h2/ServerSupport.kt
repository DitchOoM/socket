package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.textOr
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.view

// The server under test: a scripted client on a virtual link, the client's connection preface sent, our SETTINGS and its ACK read.

/** The client's connection preface (RFC 9113 §3.4): the magic, its SETTINGS, and its ACK of ours. */
internal val clientHello: ByteArray = ascii(PREFACE) + settings() + settingsAck

private val authorityH: ByteArray = bytes(0x01, 1) + ascii("h")

/** `:method GET`, `:scheme http`, `:path /` and `:authority h`, as a client's HPACK writes them. */
internal val getBlock: ByteArray = bytes(0x82, 0x86, 0x84) + authorityH

/** The same with `:method POST`. */
internal val postBlock: ByteArray = bytes(0x83, 0x86, 0x84) + authorityH

internal fun get(
    stream: Int,
    flags: Int = END_STREAM,
    vararg extra: ByteArray,
): ByteArray = headers(stream, flags, getBlock, *extra)

internal fun post(
    stream: Int,
    flags: Int = 0,
    vararg extra: ByteArray,
): ByteArray = headers(stream, flags, postBlock, *extra)

/** A `:path` literal (static name 4, no indexing). */
internal fun path(value: String): ByteArray = bytes(0x04, value.length) + ascii(value)

/** A `:method` literal (static name 2, no indexing). */
internal fun method(value: String): ByteArray = bytes(0x02, value.length) + ascii(value)

/** What the handler does with a request. */
internal sealed interface Respond {
    /** Nothing: the stream stays open for the test to answer or reset. */
    data object Never : Respond

    /** `200` with [body] as content (a Content-Length of its size), as soon as the request head is read. */
    class With(
        val body: String,
        val status: Status = Status.Ok,
    ) : Respond

    /** `200` with [body], once the request has ended (so the exchange never ends with the request unread). */
    class AtEnd(
        val body: String,
    ) : Respond

    /** `200` with no content, as soon as the request head is read. */
    data object Empty : Respond
}

/** Content of one piece of text, then its end. */
internal class Once(
    text: String,
    private val trailers: Fields = Fields.Empty,
) : MessageContent {
    private val body = ConstantBody(buffer(ascii(text)))
    private var step = 0

    override fun writeTo(out: ContentOutlet) {
        if (step == 0) {
            val segments = body.segments()
            if (out.piece(segments) == Put.Taken) step = 1 else segments.close()
        }
        if (step == 1 && out.finish(trailers) == Put.Taken) step = 2
    }
}

internal fun responseHead(
    status: Status = Status.Ok,
    vararg fields: Pair<String, String>,
): ResponseHead {
    val list = FieldList(BufferFactory.managed())
    for ((n, v) in fields) list.add(FieldName(n), v)
    return ResponseHead(status, HttpVersion.Http2, list)
}

internal fun describe(end: End): String =
    when (end) {
        is H2Violation -> "Violated:${end.path}"
        is End.PeerReset -> "PeerReset:${end.code}"
        is End.WeReset -> "WeReset:${end.code}"
        else -> end::class.simpleName ?: "End"
    }

/** What the rig's handlers do when their exchange ends. */
internal enum class Handlers {
    /** Tell the server the handler returned ([H2Server.handlerReturned]). */
    Return,

    /** Never return: the places they hold stay taken. */
    Run,
}

/** A server on a scripted link, past the client's preface. */
internal class ServerRig(
    settings: H2ServerSettings = H2ServerSettings.Default,
    options: HttpServerOptions = HttpServerOptions.Default,
    room: Int = 1 shl 20,
    hello: ByteArray = clientHello,
    bound: Int = 1 shl 20,
    watch: HttpWatch = HttpWatch.Off,
    var respond: Respond = Respond.Never,
    /** Whether the handlers return when their exchange ends, as the call layer's do. */
    val handlers: Handlers = Handlers.Return,
    memory: BufferFactory = BufferFactory.managed(),
) {
    /** What the handler saw, in order: `request 1 GET /`, `contentEnded 1 PeerFinished bytes=4`, `ended 1 WeFinished`. */
    val log = ArrayList<String>()

    /** The authority each request was handed up for, in order. */
    val authorities = ArrayList<String>()

    /** The bytes of request content, by stream. */
    val bodies = HashMap<Int, StringBuilder>()
    val server: H2Server =
        H2Server(settings, options, memory, watch) { request, stream ->
            authorities.add(request.authority.toString())
            // The copy a handler keeps names the same host as the request itself, whichever field said it.
            val copy = request.toHead(BufferFactory.managed())
            check(RequestAuthority.ofHost(copy.fields) == request.authority) {
                "${copy.fields.textOr(FieldNames.Host, "-")} is not ${request.authority}"
            }
            log.add("request ${stream.id} ${request.method} ${latin1(request.pathBytes())}")
            when (val r = respond) {
                Respond.Never -> Unit
                is Respond.AtEnd -> Unit
                Respond.Empty -> answer(stream, responseHead(), MessageContent.None)
                is Respond.With ->
                    answer(stream, responseHead(r.status, "content-length" to r.body.length.toString()), Once(r.body))
            }
            Events(stream)
        }
    val h = MachineHarness(server, VirtualClock(), bound, bound)
    private val written = ArrayList<Frame>()

    init {
        h.room(room)
        if (hello.isNotEmpty()) feed(hello)
    }

    private fun answer(
        stream: H2Stream,
        head: ResponseHead,
        content: MessageContent,
    ) {
        check(server.respond(stream, head, content) == H2Answer.Taken)
    }

    private inner class Events(
        private val stream: H2Stream,
    ) : RequestEvents {
        override fun piece(content: ByteSegments) {
            val text = latin1(content.view().slice())
            bodies.getOrPut(stream.id) { StringBuilder() }.append(text)
            content.close()
        }

        override fun contentEnded(
            end: End,
            trailers: Fields,
        ) {
            val shown =
                if (trailers.size > 0) {
                    " trailers=" + List(trailers.size) { i -> trailers.name(i).text + "=" + latin1(trailers.value(i)) }
                } else {
                    ""
                }
            val sized = if (end is End.PeerFinished) " bytes=${bodies[stream.id]?.length ?: 0}" else ""
            log.add("contentEnded ${stream.id} ${describe(end)}$sized$shown")
            val r = respond
            if (r is Respond.AtEnd && end is End.PeerFinished) {
                answer(stream, responseHead(Status.Ok, "content-length" to r.body.length.toString()), Once(r.body))
            }
        }

        override fun ended(end: End) {
            log.add("ended ${stream.id} ${describe(end)}")
            if (handlers == Handlers.Return) server.handlerReturned(stream)
        }
    }

    fun feed(b: ByteArray) {
        h.feed(buffer(b))
        collect()
    }

    fun feed(b: ReadBuffer) {
        h.feed(b)
        collect()
    }

    private fun collect() {
        h.flush()
        written.addAll(parseFrames(h.writtenBytes()))
    }

    /** Every frame the server wrote since the last call (its preface included until taken). */
    fun frames(): List<Frame> {
        collect()
        val out = ArrayList(written)
        written.clear()
        return out
    }

    fun goAwayCode(frames: List<Frame>): Long = frames.firstOrNull { it.type == GOAWAY }?.int(4) ?: -1

    fun goAwayLast(frames: List<Frame>): Long = frames.firstOrNull { it.type == GOAWAY }?.int(0) ?: -1

    fun resetCode(
        frames: List<Frame>,
        stream: Int,
    ): Long = frames.firstOrNull { it.type == RST_STREAM && it.stream == stream }?.int(0) ?: -1

    /** The response `:status` the server wrote on [stream] first, as its decoded fields, or empty. */
    private val blocks = BlockReader()

    fun heads(frames: List<Frame>): List<Pair<Int, List<Pair<String, String>>>> =
        frames.filter { it.type == HEADERS || it.type == CONTINUATION }.map { it.stream to blocks.fields(it.payload) }
}
