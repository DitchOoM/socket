package com.ditchoom.http.h1

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Method
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.valueText
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.conformance.Metering
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.view

/** One message as a peer read it: its start line, its fields (`name: value`, name lower-cased) and its content. */
internal data class WireMessage(
    val start: String,
    val fields: List<String>,
    val body: String,
)

/** How the connection ended after the bytes. */
internal enum class WireEnd {
    /** The peer finished and nothing was refused (a message cut short by the finish is not a refusal: its end is the peer's). */
    Accepted,

    /** A rule of RFC 9110 / 9112, or one of our bounds, was broken: the connection was refused. */
    Refused,
}

/** What a machine of ours read from a stream of bytes: the messages it handed up, in order, and how it ended. Compared by value. */
internal data class WireTrace(
    val messages: List<WireMessage>,
    val end: WireEnd,
)

private fun fieldLines(fields: Fields): List<String> =
    List(fields.size) { "${fields.name(it).text}: ${fields.valueText(it).trim(' ', '\t')}" }

private fun text(bytes: ReadBuffer): String {
    val sb = StringBuilder()
    while (bytes.hasRemaining()) sb.append((bytes.readByte().toInt() and 0xFF).toChar())
    return sb.toString()
}

/** Fewer bytes than any request message takes (the shortest, `GET / HTTP/1.1` and its line ends, is 18). */
private const val MIN_REQUEST = 8

/** The bytes of [steps] as the cuts [runServerCase] and [runCase] take, with the full text. */
internal fun textOf(steps: List<Step>): String {
    val sb = StringBuilder()
    for (step in steps) if (step is Step.Peer) sb.append(text(step.bytes.slice()))
    return sb.toString()
}

internal fun cutsOf(steps: List<Step>): IntArray {
    var at = 0
    val ends = ArrayList<Int>()
    for (step in steps) {
        if (step is Step.Peer) {
            at += step.bytes.remaining()
            ends += at
        }
    }
    return ends.toIntArray()
}

private fun endOf(transcriptEnd: String): WireEnd =
    if (transcriptEnd.contains("Violated") || transcriptEnd.contains("Overrun")) WireEnd.Refused else WireEnd.Accepted

/**
 * [steps] fed to a fresh server that answers nothing, then the peer finishing. Messages are the requests it handed up with
 * the content it read.
 */
internal fun serverTrace(steps: List<Step>): WireTrace {
    val log = EventLog()
    val messages = ArrayList<Builder>()
    val requests =
        Requests { request, _ ->
            val m = Builder("${request.method} ${request.target} ${request.version.minor}", fieldLines(request.fields))
            messages += m
            m.events()
        }
    val text = textOf(steps)
    // This server answers nothing, so the in-flight bound is reached by pipelining alone, and no message is shorter than
    // MIN_REQUEST bytes: a bound of text / MIN_REQUEST + 1 is never reached, and a server's tables are sized by it (4096
    // slots built for each of the tens of thousands of runs of a table cost more than the parsing).
    val server =
        H1Server(H1ServerSettings.Default.withMaxInFlight(text.length / MIN_REQUEST + 1), HttpServerOptions.Default, testMemory, requests)
    val h = MachineHarness(LoggedServer(server, log))
    h.metering = Metering.Examined
    h.room(Int.MAX_VALUE)
    val bytes = wire(text)
    var from = 0
    for (to in cutsOf(steps)) {
        if (h.isEnded || h.hasRefused) break
        val piece = bytes.slice()
        piece.setLimit(to)
        piece.position(from)
        h.feed(piece)
        from = to
    }
    if (!h.isEnded) h.flush()
    if (!h.isEnded && !h.hasRefused) h.finish()
    if (!h.isEnded) h.end(End.PeerFinished)
    return WireTrace(messages.map { it.done() }, endOf(log.transcript().substringAfterLast("end(")))
}

private class Builder(
    val start: String,
    val fields: List<String>,
) {
    val body = StringBuilder()
    var whole = false

    fun done() = WireMessage(start, fields, body.toString())

    fun events() =
        object : RequestEvents {
            override fun piece(content: ByteSegments) {
                body.append(text(content.view()))
                content.close()
            }

            override fun contentEnded(
                end: End,
                trailers: Fields,
            ) {
                whole = end is End.PeerFinished
            }

            override fun ended(end: End) = Unit
        }
}

/**
 * [steps] fed to a fresh client that sent one GET: the response it handed up (one message), and how the connection ended.
 * A client reads one exchange at a time, so a second response in the bytes is its own refusal.
 */
internal fun clientTrace(steps: List<Step>): WireTrace {
    val log = EventLog()
    val client = H1Client(H1Settings.Default, testMemory)
    val messages = ArrayList<ResponseBuilder>()
    val events =
        object : com.ditchoom.http.ResponseEvents<ReceivedResponse> {
            override fun head(response: ReceivedResponse) {
                messages +=
                    ResponseBuilder("${response.version.minor} ${response.status.code}", fieldLines(response.fields))
            }

            override fun piece(content: ByteSegments) {
                messages.last().body.append(text(content.view()))
                content.close()
            }

            override fun ended(
                end: End,
                trailers: Fields,
            ) {
                if (messages.isNotEmpty()) messages.last().whole = end is End.PeerFinished
            }
        }
    client.send(requestHead(Method.Get, "/", "Host" to "h"), com.ditchoom.http.MessageContent.None, events)
    val h = MachineHarness(LoggedClient(client, log))
    h.metering = Metering.Examined
    h.room(Int.MAX_VALUE)
    val bytes = wire(textOf(steps))
    var from = 0
    for (to in cutsOf(steps)) {
        if (h.isEnded || h.hasRefused) break
        val piece = bytes.slice()
        piece.setLimit(to)
        piece.position(from)
        h.feed(piece)
        from = to
    }
    if (!h.isEnded) h.flush()
    if (!h.isEnded && !h.hasRefused) h.finish()
    if (!h.isEnded) h.end(End.PeerFinished)
    return WireTrace(
        messages.map { WireMessage(it.start, it.fields, it.body.toString()) },
        endOf(log.transcript().substringAfterLast("end(")),
    )
}

private class ResponseBuilder(
    val start: String,
    val fields: List<String>,
) {
    val body = StringBuilder()
    var whole = false
}
