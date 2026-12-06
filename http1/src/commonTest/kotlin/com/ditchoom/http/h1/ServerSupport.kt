package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.sansio.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness

/** A response head with [fields] as `name: value` pairs, in order. */
fun responseHead(
    status: Status,
    vararg fields: Pair<String, String>,
    version: HttpVersion = HttpVersion.Http11,
): ResponseHead {
    val list = FieldList(BufferFactory.managed())
    for ((n, v) in fields) list.add(FieldName(n.lowercase()), v)
    return ResponseHead(status, version, list)
}

/**
 * Every request the server reads, logged into [log]; each answered by [answer] inside the head's call (nothing when it
 * returns without responding). [exchanges] keeps them in order for a test that answers later.
 */
class LoggedRequests(
    private val log: EventLog,
    private val answer: (server: H1Server, request: ReceivedRequest, exchange: H1Exchange) -> Unit = { _, _, _ -> },
) : Requests {
    lateinit var server: H1Server
    val exchanges = ArrayList<H1Exchange>()
    val ends = ArrayList<End<*>>()
    var contentEnds = 0

    /**
     * The exchanges' ends, in their order: kept apart from [log] because when one ends against the next request's events
     * depends on when the host flushes, not on the bytes.
     */
    val ended = StringBuilder()

    override fun request(
        request: ReceivedRequest,
        exchange: H1Exchange,
    ): RequestEvents {
        exchanges.add(exchange)
        log.event(
            "request ${exchange.sequence} ${request.method} ${request.target} ${request.version} ${render(
                request.fields,
            )} ${request.framing}",
        )
        answer(server, request, exchange)
        return Events(exchange.sequence)
    }

    private inner class Events(
        private val seq: Long,
    ) : RequestEvents {
        override fun piece(content: Kept) = log.piece(content, Mark.None)

        override fun contentEnded(end: End<*>) {
            contentEnds++
            log.piece(ReadBuffer.EMPTY_BUFFER, Mark.EndOfMessage)
            val trailers = if (end is End.ByPeer.Finished<*>) " trailers=${render(end.trailers)}" else ""
            log.event("content $seq $end$trailers")
        }

        override fun ended(end: End<*>) {
            ends.add(end)
            ended.append("exchange $seq $end;")
        }
    }
}

/** The server as its session sees it: the connection's verdict reported once, at its end. */
class LoggedServer(
    val server: H1Server,
    private val log: EventLog,
) : Machine by server {
    override fun onEnd(
        end: End<*>,
        now: Nanos,
    ) {
        server.onEnd(end, now)
        log.ended(server.verdict(end))
    }
}

/** A server, its log and its harness, answered by [answer] as [LoggedRequests] does. */
class ServerRig(
    settings: H1ServerSettings = H1ServerSettings.Default,
    answer: (server: H1Server, request: ReceivedRequest, exchange: H1Exchange) -> Unit = { _, _, _ -> },
) {
    val log = EventLog()
    val requests = LoggedRequests(log, answer)
    val server = H1Server(settings, requests).also { requests.server = it }
    val h = MachineHarness(LoggedServer(server, log))

    init {
        h.room(Int.MAX_VALUE)
    }
}

/** Answers every request with 200 and [body] (Content-Length framed), inside the head's call. */
fun answerWith(body: String): (H1Server, ReceivedRequest, H1Exchange) -> Unit =
    { server, _, exchange ->
        server.respond(exchange, responseHead(Status.Ok, "Content-Length" to body.length.toString()), ScriptedContent(listOf(body)))
    }

/**
 * Feeds [requestBytes] to a fresh server cut at [cuts] (piece ends, ascending; the last is the size), then the peer
 * finishing. Answers everything observable: the bytes written, every event, and the connection's verdict.
 */
fun runServerCase(
    requestBytes: String,
    cuts: IntArray,
    settings: H1ServerSettings = H1ServerSettings.Default,
    answer: (H1Server, ReceivedRequest, H1Exchange) -> Unit = answerWith("ok"),
): String {
    val rig = ServerRig(settings, answer)
    val h = rig.h
    val bytes = wire(requestBytes)
    var from = 0
    for (to in cuts) {
        if (h.isEnded || h.hasRefused) break
        val piece = bytes.slice()
        piece.setLimit(to)
        piece.position(from)
        h.feed(piece)
        from = to
    }
    val written = StringBuilder(h.written())
    if (!h.isEnded) h.flush()
    if (!h.isEnded && !h.hasRefused) h.finish()
    written.append(h.written())
    if (!h.isEnded) h.end(End.ByPeer.Finished(Unit, PeerReason.None, Fields.Empty))
    h.assertNothingKept()
    return "written: $written\nlog: ${rig.log.transcript()}\nexchanges: ${rig.requests.ended}"
}

/** [requestBytes] fed whole, cut at every offset, and one byte at a time must give one and the same outcome. */
fun assertServerSameAtEverySplit(
    name: String,
    requestBytes: String,
    settings: H1ServerSettings = H1ServerSettings.Default,
    answer: (H1Server, ReceivedRequest, H1Exchange) -> Unit = answerWith("ok"),
): String {
    val size = requestBytes.length
    val whole = runServerCase(requestBytes, intArrayOf(size), settings, answer)
    for (k in 1 until size) {
        kotlin.test.assertEquals(whole, runServerCase(requestBytes, intArrayOf(k, size), settings, answer), "$name: split at $k of $size")
    }
    kotlin.test.assertEquals(whole, runServerCase(requestBytes, IntArray(size) { it + 1 }, settings, answer), "$name: byte by byte")
    return whole
}
