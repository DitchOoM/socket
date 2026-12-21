package com.ditchoom.http.h1.testkit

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
import com.ditchoom.http.ResponseContent
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.http.h1.ResponseContent
import com.ditchoom.http.valueText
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
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.EventLog

// The fixtures the HTTP/1.1 suites (and any test that drives an HTTP/1.1 machine) stand on.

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

private fun render(fields: Fields): String = (0 until fields.size).joinToString("") { "[${fields.name(it).text}=${fields.valueText(it)}]" }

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

/** An [engine] as its session sees it: the connection's verdict reported once, at its end. */
class LoggedEngine(
    private val engine: Http1ClientEngine,
    private val log: EventLog,
) : Machine by engine {
    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        engine.onEnd(end, now)
        log.ended(engine.verdict(end))
    }
}

/** Content (of a request or a response) from a list of pieces then trailers, offered as room allows; records what was taken. */
class ScriptedContent(
    private val pieces: List<String>,
    private val trailers: Fields = Fields.Empty,
) : RequestContent,
    ResponseContent {
    private var next = 0
    private var phase = Phase.Offering

    private enum class Phase { Offering, Finished }

    /** Whether the trailers (the end of the content) were taken. */
    val finished: Boolean get() = phase == Phase.Finished
    private val buffers = pieces.map { ConstantBody(wire(it)) }

    override fun writeTo(out: ContentOutlet) {
        while (next < pieces.size) {
            if (!out.offer(buffers[next])) return
            next++
        }
        if (phase == Phase.Offering && out.finish(trailers) == Put.Taken) phase = Phase.Finished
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

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
