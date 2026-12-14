package com.ditchoom.http.h2

import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/**
 * What the client does with a request body in flight (RFC 9113 sections 5.1.2, 6.5.3, 6.9.1, 6.9.2) when the server's SETTINGS
 * and WINDOW_UPDATEs change its room: the DATA payloads written when the request opens, the DATA written after the server's
 * bytes, whether a second request was refused as busy, and whether the connection is still serving. The mirror of the h2spec
 * server cases that set a window or a stream limit and then send a request.
 */
internal data class BodyFlow(
    val first: List<String>,
    val after: List<String>,
    val secondBusy: Boolean? = null,
    val alive: Boolean = true,
)

private class FlowRow(
    val id: CaseId,
    val hello: ByteArray,
    val peer: ByteArray,
    val expected: BodyFlow,
    val second: Boolean = false,
)

private fun http2(
    section: String,
    number: Int,
) = CaseId.H2Spec(H2SpecGroup.Http2, section, number)

private const val INITIAL_WINDOW_SIZE = 0x4
private const val MAX_CONCURRENT_STREAMS = 0x3

internal class RequestFlowTable : ConformanceTable<BodyFlow>("h2-request") {
    override val workBudget get() = WorkBudget(base = 48, perByte = 10)

    private val rows =
        listOf(
            // 5.1.2: a stream past the server's MAX_CONCURRENT_STREAMS is refused before anything is sent for it
            FlowRow(
                http2("5.1.2", 1),
                settings(MAX_CONCURRENT_STREAMS to 1L) + settingsAck,
                ByteArray(0),
                BodyFlow(first = listOf("0123456789", ""), after = emptyList(), secondBusy = true),
                second = true,
            ),
            // 6.5.3: of several values for one setting in a frame, the last one holds
            FlowRow(
                http2("6.5.3", 1),
                settings(INITIAL_WINDOW_SIZE to 2L, INITIAL_WINDOW_SIZE to 5L) + settingsAck,
                frame(WINDOW_UPDATE, 0, 1, int32(100)),
                BodyFlow(first = listOf("01234"), after = listOf("56789", "")),
            ),
            // 6.9.1: a window of 1 lets one octet of the body out
            FlowRow(
                http2("6.9.1", 1),
                settings(INITIAL_WINDOW_SIZE to 1L) + settingsAck,
                frame(WINDOW_UPDATE, 0, 1, int32(100)),
                BodyFlow(first = listOf("0"), after = listOf("123456789", "")),
            ),
            // 6.9.2: INITIAL_WINDOW_SIZE changed after the request's HEADERS went out moves the open stream's window by the difference
            FlowRow(
                http2("6.9.2", 1),
                settings(INITIAL_WINDOW_SIZE to 4L) + settingsAck,
                settings(INITIAL_WINDOW_SIZE to 8L),
                BodyFlow(first = listOf("0123"), after = listOf("4567")),
            ),
            // 6.9.2: a change that makes the window negative is no error; nothing is sent until updates make it positive again
            FlowRow(
                http2("6.9.2", 2),
                settings(INITIAL_WINDOW_SIZE to 4L) + settingsAck,
                settings(INITIAL_WINDOW_SIZE to 2L) + frame(WINDOW_UPDATE, 0, 1, int32(2)) + frame(WINDOW_UPDATE, 0, 1, int32(3)),
                BodyFlow(first = listOf("0123"), after = listOf("456")),
            ),
        )

    override val cases: List<Case<BodyFlow>> = rows.map { Case(it.id, script { peer(buffer(it.peer)) }, it.expected) }

    private val byId = rows.associateBy { it.id }

    override fun observe(
        case: Case<BodyFlow>,
        steps: List<Step>,
    ): BodyFlow {
        val row = byId.getValue(case.id)
        val rig = Rig(hello = row.hello)
        rig.frames()
        val post = request(Method.Post, "/", "host" to "h")
        rig.open(post, Scripted(listOf("0123456789")))
        val first = rig.frames().filter { it.type == DATA }.map { it.payload.decodeToString() }
        var busy: Boolean? = null
        if (row.second) {
            busy =
                rig.client
                    .send(request(Method.Get, "/", "host" to "h"), com.ditchoom.http.RequestContent.None, Recorded(rig.log, "t"))
                    .fold({ false }, { true }, { false })
        }
        for (step in steps) if (step is Step.Peer && !rig.h.isEnded) rig.h.feed(step.bytes)
        val frames = rig.frames()
        val after = frames.filter { it.type == DATA }.map { it.payload.decodeToString() }
        return BodyFlow(first, after, busy, rig.goAwayCode(frames) < 0 && !rig.h.isEnded)
    }
}
