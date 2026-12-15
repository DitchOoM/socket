package com.ditchoom.http.h1

import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.conformance.Metering
import kotlin.test.assertEquals

/** The ASCII bytes of [text] as a buffer, position 0. */
fun wire(text: String): ReadBuffer {
    val b = BufferFactory.managed().allocate((maxOf(1, text.length)).bytes)
    for (c in text) b.writeByte(c.code.toByte())
    b.resetForRead()
    return b
}

/** A request head with [fields] as `name: value` pairs, in order. */
fun requestHead(
    method: Method,
    target: String,
    vararg fields: Pair<String, String>,
    version: HttpVersion = HttpVersion.Http11,
): RequestHead {
    val list = FieldList(BufferFactory.managed())
    for ((n, v) in fields) list.add(FieldName(n.lowercase()), v)
    return RequestHead(method, RequestTarget(target), version, list)
}

/** Renders every exchange event into [log]: heads and ends as events, content as one message per exchange. */
class LoggedResponse(
    private val log: EventLog,
) : ResponseEvents<ReceivedResponse> {
    var ends = 0
    val endList = ArrayList<End>()

    override fun head(response: ReceivedResponse) = log.event("head ${response.status} ${render(response.fields)} ${response.framing}")

    override fun piece(content: ByteSegments) = log.piece(content, Mark.None)

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        ends++
        endList.add(end)
        log.piece(ReadBuffer.EMPTY_BUFFER, Mark.EndOfMessage)
        val shown = if (end is End.PeerFinished) " trailers=${render(trailers)}" else ""
        log.event("exchange ${end::class.simpleName} $end$shown")
    }
}

/** The client as its session sees it: the connection's verdict reported once, at its end. */
class LoggedClient(
    val client: H1Client,
    private val log: EventLog,
) : Machine by client {
    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        client.onEnd(end, now)
        log.ended(client.verdict(end))
    }
}

/** Content (of a request or a response) from a list of pieces then trailers, offered as room allows; records what was taken. */
class ScriptedContent(
    private val pieces: List<String>,
    private val trailers: Fields = Fields.Empty,
) : RequestContent,
    ResponseContent {
    private var next = 0
    var finished = false
    private val buffers = pieces.map { ConstantBody(wire(it)) }

    override fun writeTo(out: ContentOutlet) {
        while (next < pieces.size) {
            if (!out.offer(buffers[next])) return
            next++
        }
        if (!finished && out.finish(trailers) == Put.Taken) finished = true
    }
}

/** A machine above a switch that records what it is offered and echoes nothing. */
class RecordingMachine(
    private val log: EventLog,
) : Machine {
    var opened = 0

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        log.piece(input.bytes, Mark.None)
        if (mark != Mark.None) log.event("above $mark")
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (opened++ == 0) log.event("above opened")
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        log.piece(ReadBuffer.EMPTY_BUFFER, Mark.EndOfMessage)
        log.event("above ended $end")
    }
}

/** One exchange: the request, its content pieces, the response bytes as they arrive, and the settings. */
class ClientCase(
    val name: String,
    val request: RequestHead,
    val response: String,
    val content: List<String> = emptyList(),
    val settings: H1Settings = H1Settings.Default,
    val upgrade: Boolean = false,
)

/**
 * Runs [case] with its response cut at [cuts] (piece ends, ascending; the last is the size), then the peer finishing.
 * Answers everything observable: the bytes written, every event, the exchange's end and the connection's verdict.
 */
fun runCase(
    case: ClientCase,
    cuts: IntArray,
): String {
    val (written, transcript) = runCaseParts(case, cuts)
    return "written: $written\n$transcript"
}

/** [runCase] as its two parts: the bytes written, and the transcript of every event and the ends. */
fun runCaseParts(
    case: ClientCase,
    cuts: IntArray,
): Pair<String, String> {
    val log = EventLog()
    val client = H1Client(case.settings)
    val content = if (case.content.isEmpty()) RequestContent.None else ScriptedContent(case.content)
    val events = LoggedResponse(log)
    if (case.upgrade) client.upgrade(case.request, content, events, RecordingMachine(log)) else client.send(case.request, content, events)
    val h = MachineHarness(LoggedClient(client, log))
    h.metering = Metering.Examined
    h.room(Int.MAX_VALUE)
    val bytes = wire(case.response)
    var from = 0
    for (to in cuts) {
        if (h.isEnded || h.hasRefused) break
        val piece = bytes.slice()
        piece.setLimit(to)
        piece.position(from)
        h.feed(piece)
        from = to
    }
    val written = h.written()
    if (!h.isEnded) h.flush()
    if (!h.isEnded && !h.hasRefused) h.finish()
    if (!h.isEnded) h.end(End.PeerFinished)
    h.assertNothingKept()
    return written to log.transcript()
}

/** [case] fed whole, cut at every offset, and one byte at a time must give one and the same outcome. */
fun assertSameAtEverySplit(case: ClientCase): String {
    val size = case.response.length
    val whole = runCase(case, intArrayOf(size))
    for (k in 1 until size) assertEquals(whole, runCase(case, intArrayOf(k, size)), "${case.name}: split at $k of $size")
    assertEquals(whole, runCase(case, IntArray(size) { it + 1 }), "${case.name}: byte by byte")
    return whole
}

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
