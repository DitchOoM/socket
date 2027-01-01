package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.conformance.Metering

/** Where the machines under test build what does not fit the room of an outlet. */
val testMemory: BufferFactory = BufferFactory.managed()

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
    val ends = ArrayList<End>()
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
        override fun piece(content: ByteSegments) = log.piece(content, Mark.None)

        override fun contentEnded(
            end: End,
            trailers: Fields,
        ) {
            contentEnds++
            log.piece(ReadBuffer.EMPTY_BUFFER, Mark.EndOfMessage)
            val shown = if (end is End.PeerFinished) " trailers=${render(trailers)}" else ""
            log.event("content $seq $end$shown")
        }

        override fun ended(end: End) {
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
        end: Failure,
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
    /** The most the link below holds unread for the machine. */
    hold: Int = 64 * 1024,
    options: HttpServerOptions = HttpServerOptions.Default,
) {
    val log = EventLog()
    val requests = LoggedRequests(log, answer)
    val server = H1Server(settings, options, testMemory, requests).also { requests.server = it }
    val h = MachineHarness(LoggedServer(server, log), VirtualClock(), hold, hold)

    init {
        h.metering = Metering.Examined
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
 * finishing. Answers everything observable: the bytes written with our finish as `|Finished|`, every event, and the
 * connection's verdict.
 */
fun runServerCase(
    requestBytes: String,
    cuts: IntArray,
    settings: H1ServerSettings = H1ServerSettings.Default,
    answer: (H1Server, ReceivedRequest, H1Exchange) -> Unit = answerWith("ok"),
    options: HttpServerOptions = HttpServerOptions.Default,
): String {
    val rig = ServerRig(settings, answer, options = options)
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
    val written = StringBuilder(hexToText(h.writtenHex()))
    if (!h.isEnded) h.flush()
    if (!h.isEnded && !h.hasRefused) h.finish()
    written.append(hexToText(h.writtenHex()))
    if (!h.isEnded) h.end(End.PeerFinished)
    h.assertNothingKept()
    return "written: $written\nlog: ${rig.log.transcript()}\nexchanges: ${rig.requests.ended}"
}

/** [requestBytes] fed whole, cut at every offset, and one byte at a time must give one and the same outcome. */
fun assertServerSameAtEverySplit(
    name: String,
    requestBytes: String,
    settings: H1ServerSettings = H1ServerSettings.Default,
    answer: (H1Server, ReceivedRequest, H1Exchange) -> Unit = answerWith("ok"),
    options: HttpServerOptions = HttpServerOptions.Default,
): String {
    val size = requestBytes.length
    val whole = runServerCase(requestBytes, intArrayOf(size), settings, answer, options)
    for (k in 1 until size) {
        kotlin.test.assertEquals(
            whole,
            runServerCase(requestBytes, intArrayOf(k, size), settings, answer, options),
            "$name: split at $k of $size",
        )
    }
    kotlin.test.assertEquals(
        whole,
        runServerCase(requestBytes, IntArray(size) { it + 1 }, settings, answer, options),
        "$name: byte by byte",
    )
    return whole
}

/**
 * How a fuzzed server answers, by [mode]: 0 at once with a length, 1 at once chunked, 2 never (the connection's own
 * answers only). A request that may switch (an Upgrade field in HTTP/1.1, or CONNECT) is always switched: declining it
 * leaves the bytes after it waiting on `Next.reoffer` (a5/reoffer, see ServerInterleavingTest's ignored cases), so the
 * decline joins the fuzzed answers once that lands. Every answer is one the request allows, so a finding is the
 * machine's, never the answer's.
 */
fun fuzzAnswer(mode: Int): (H1Server, ReceivedRequest, H1Exchange) -> Unit =
    { server, request, x ->
        val method = request.method
        val mayUpgrade = request.version.minor == 1 && (0 until request.fields.size).any { request.fields.name(it).text == "upgrade" }
        when {
            method == com.ditchoom.http.Method.Connect ->
                server.switchTo(
                    x,
                    responseHead(Status.Ok),
                    RecordingMachine(
                        com.ditchoom.sansio.testkit
                            .EventLog(),
                    ),
                )
            mayUpgrade ->
                server.switchTo(
                    x,
                    responseHead(Status.SwitchingProtocols),
                    RecordingMachine(
                        com.ditchoom.sansio.testkit
                            .EventLog(),
                    ),
                )
            mode == 2 -> Unit
            method == com.ditchoom.http.Method.Head ->
                server.respond(
                    x,
                    responseHead(Status.NotFound, "Content-Length" to "0"),
                    MessageContent.None,
                )
            mode == 1 -> server.respond(x, responseHead(Status.Ok), ScriptedContent(listOf("ab", "c")))
            else -> server.respond(x, responseHead(Status.Ok, "Content-Length" to "2"), ScriptedContent(listOf("ok")))
        }
    }

/**
 * The settings fuzzing runs under: the in-flight bound counts answers not yet written, so whether it is reached depends
 * on when the host flushes, not on the bytes; it is set past anything a fuzz input can pipeline (its own test pins it).
 */
val fuzzSettings: H1ServerSettings = H1ServerSettings.Default.withMaxInFlight(4096)

/** The server modes [fuzzAnswer] knows. */
const val FUZZ_ANSWERS: Int = 3

/**
 * [outcome] without what depends on when the host flushed rather than on the bytes: the interim `100 Continue` (RFC
 * 9110 §10.1.1 lets a server omit it once content arrived) and an added `connection: close` (a head written before a
 * later refusal cannot announce it; our finish, kept as `|Finished|`, is the close itself). Split-invariance compares
 * everything else.
 */
fun withoutContinue(outcome: String): String = outcome.replace("HTTP/1.1 100 Continue\r\n\r\n", "").replace("connection: close\r\n", "")
