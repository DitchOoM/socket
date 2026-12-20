@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.bufferOf
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.varint
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

// A WebTransport data stream's header (draft-ietf-webtrans-http3-17 §4.2, §4.3, §4.6, §6): the stream type or signal, then
// the session id, then the application's bytes. The peer's stream bytes are cut at every split and played on a real server
// connection over a fake QUIC connection, with the sessions of the row's setting.

/** The sessions that exist when the peer's stream arrives. */
private enum class Sessions {
    /** Session 0 is open and handles the streams it is given. */
    Open,

    /** Session 0 was open, and has ended. */
    Ended,

    /** No CONNECT has named any session. */
    None,
}

/** What the stream came to once its script had played, and the read deadline had (or had not) passed. */
internal data class StreamVerdict(
    /** The application bytes the session's handler read, or null if it was given no stream. */
    val delivered: List<Int>?,
    /** What this side did to the stream: the reset and stop it sent. */
    val wrote: List<EndpointDid>,
    /** The code the connection was closed with, or null if it stayed up. */
    val connectionClosedWith: Long?,
    /** How many streams wait for a session (the router's holds). */
    val held: Int,
) {
    override fun toString(): String =
        buildString {
            append("delivered=").append(delivered ?: "none")
            append(" wrote=").append(wrote)
            append(" connectionClosedWith=").append(connectionClosedWith?.let { "0x" + it.toString(16) } ?: "stayed up")
            append(" held=").append(held)
        }
}

private class HeaderRow(
    val id: CaseId,
    val sessions: Sessions,
    val streamId: Long,
    /** The stream's bytes, as one peer step. */
    val bytes: List<Int>,
    val fin: Boolean,
    /** Seconds past before the verdict is read: the connection's 15 s read deadline decides held streams. */
    val wait: Int,
    val verdict: StreamVerdict,
)

private val GONE = WebTransportWire.WT_SESSION_GONE
private val BUFFERED = WebTransportWire.WT_BUFFERED_STREAM_REJECTED
private const val UNI = 0x54L
private const val BIDI = 0x41L
private val APP = listOf(9)

private fun delivered(app: List<Int> = APP) = StreamVerdict(app, emptyList(), null, 0)

private fun closed(code: Long) = StreamVerdict(null, emptyList(), code, 0)

/** A stream this side turns away: a bidirectional one is reset and stopped, a unidirectional one (nothing to send on) stopped. */
private fun refused(
    code: Long,
    bidirectional: Boolean,
) = StreamVerdict(
    null,
    if (bidirectional) listOf(EndpointDid.Reset(code), EndpointDid.Stopped(code)) else listOf(EndpointDid.Stopped(code)),
    null,
    0,
)

private fun held() = StreamVerdict(null, emptyList(), null, 1)

private fun rows(): List<HeaderRow> {
    val rows = ArrayList<HeaderRow>()

    fun row(
        rule: String,
        sessions: Sessions,
        streamId: Long,
        bytes: List<Int>,
        verdict: StreamVerdict,
        section: String = "§4.2",
        fin: Boolean = false,
        wait: Int = 0,
    ) {
        rows += HeaderRow(wtId(section, rule), sessions, streamId, bytes, fin, wait, verdict)
    }

    fun wide(
        value: Long,
        width: Int,
    ): List<Int> {
        val prefix = mapOf(2 to 0x40, 4 to 0x80, 8 to 0xC0).getValue(width)
        return (width - 1 downTo 0).map { shift ->
            val byte = ((value shr (8 * shift)) and 0xFF).toInt()
            if (shift == width - 1) byte or prefix else byte
        }
    }
    // a client-initiated unidirectional stream is 2, 6, 10 ...; a client-initiated bidirectional one 4, 8 ...
    for (
    (name, type, streamId, section) in
    listOf(
        Quad("unidirectional stream", UNI, 2L, "§4.2"),
        Quad("bidirectional stream", BIDI, 4L, "§4.3"),
    )
    ) {
        row(
            "a $name's type, session id, then application bytes: the bytes reach the session's handler",
            Sessions.Open,
            streamId,
            varint(type) + varint(0) + APP,
            delivered(),
            section,
        )
        row(
            "a $name's session id may be written wide (2 bytes)",
            Sessions.Open,
            streamId,
            varint(type) + wide(0, 2) + APP,
            delivered(),
            section,
        )
        row(
            "a $name's session id may be written wide (8 bytes)",
            Sessions.Open,
            streamId,
            varint(type) + wide(0, 8) + APP,
            delivered(),
            section,
        )
        for (bad in listOf(1L, 2L, 3L, 6L, 0x3FFF_FFFF_FFFF_FFFFL)) {
            row(
                "a $name naming session id $bad, which is no client-initiated bidirectional stream id, closes the connection with H3_ID_ERROR",
                Sessions.Open,
                streamId,
                varint(type) + varint(bad) + APP,
                closed(Http3ErrorCode.ID_ERROR),
                section,
            )
        }
        row(
            "a $name for a session that ended is reset with WT_SESSION_GONE",
            Sessions.Ended,
            streamId,
            varint(type) + varint(0) + APP,
            refused(
                GONE,
                type == BIDI,
            ),
            "§6",
        )
        row(
            "a $name for a session not yet known is held, not refused (§4.6)",
            Sessions.None,
            streamId,
            varint(type) + varint(4) + APP,
            held(),
            "§4.6",
        )
        row(
            "a $name held past the read deadline is rejected with WT_BUFFERED_STREAM_REJECTED",
            Sessions.None,
            streamId,
            varint(type) + varint(4) + APP,
            refused(BUFFERED, type == BIDI),
            "§4.6",
            wait = 16,
        )
    }
    row(
        "a unidirectional stream whose FIN comes inside its session id is dropped, with nothing sent: it ended itself",
        Sessions.Open,
        2,
        varint(UNI) + listOf(0x40),
        StreamVerdict(null, emptyList(), null, 0),
        fin = true,
    )
    return rows
}

private data class Quad(
    val name: String,
    val type: Long,
    val streamId: Long,
    val section: String,
)

internal class WebTransportStreamHeaderConformanceTest : ConformanceTable<StreamVerdict>("webtransport-stream-header") {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private val table = rows()

    override val cases: List<Case<StreamVerdict>> =
        table.map { row ->
            Case(
                row.id,
                script {
                    peer(bufferOf(ByteArray(row.bytes.size) { row.bytes[it].toByte() }))
                    if (row.fin) peerFinishes()
                },
                row.verdict,
            )
        }

    override fun observe(
        case: Case<StreamVerdict>,
        steps: List<Step>,
    ): StreamVerdict {
        val row = table.first { it.id == case.id }
        val scope = TestScope()
        val rig = scope.serverRig()
        var delivered: List<Int>? = null
        if (row.sessions != Sessions.None) {
            val handler =
                Handles { stream ->
                    when (stream) {
                        is WebTransportReceiveStream -> stream.read { delivered = taken(this) }
                        is WebTransportStream -> {
                            val receivePair = stream
                            val receive = receivePair.receive
                            receive.read { delivered = taken(this) }
                        }
                        else -> Unit
                    }
                }
            val session = scope.open(rig.admitted(0), handler)
            scope.runCurrent()
            if (row.sessions == Sessions.Ended) {
                session.connect.fin()
                scope.runCurrent()
            }
        }
        val peer = ConnectStreamPeer()
        rig.arrive(peerStream(row.streamId, peer))
        scope.runCurrent()
        for (step in steps) {
            when (step) {
                is Step.Peer -> peer.send(step.bytes.drain())
                Step.PeerFinishes -> peer.fin()
                else -> error("a stream header row has bytes and a FIN")
            }
            scope.runCurrent()
        }
        if (row.wait > 0) scope.advanceTimeBy(row.wait.seconds)
        scope.runCurrent()
        val verdict =
            StreamVerdict(
                delivered,
                peer.did.toList(),
                if (rig.connection.closeErrorCode.isCompleted) rig.connection.closeErrorCode.getCompleted() else null,
                rig.holds.count,
            )
        scope.cancel()
        return verdict
    }

    private fun ReadBuffer.drain(): List<Int> = List(remaining()) { readByte().toInt() and 0xFF }
}
