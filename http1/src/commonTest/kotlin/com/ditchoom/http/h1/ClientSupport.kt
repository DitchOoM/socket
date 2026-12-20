package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.RecordingMachine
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
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.conformance.Metering
import kotlin.test.assertEquals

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
