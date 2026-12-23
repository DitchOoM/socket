package com.ditchoom.http.h2

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.testkit.client.AfterAnswer
import com.ditchoom.http.testkit.client.AnswerAt
import com.ditchoom.http.testkit.client.AnsweredWhile
import com.ditchoom.http.testkit.client.AppHeard
import com.ditchoom.http.testkit.client.CallRun
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.ConnectionAfter
import com.ditchoom.http.testkit.client.EarlyAnswerRun
import com.ditchoom.http.testkit.client.EarlyAnswerScript
import com.ditchoom.http.testkit.client.GatedContent
import com.ditchoom.http.testkit.client.HeardCall
import com.ditchoom.http.testkit.client.HttpClientRig
import com.ditchoom.http.testkit.client.PeerSaw
import com.ditchoom.http.testkit.client.ResponseEnd
import com.ditchoom.http.testkit.client.TrackedPieces
import com.ditchoom.http.testkit.client.WriterSaw
import com.ditchoom.http.testkit.server.Heard

/** The HTTP/2 client machine on a scripted link: a stream window of one piece makes the second write wait. */
class H2EarlyAnswerRig : HttpClientRig {
    override val version: HttpVersion = HttpVersion.Http2

    override suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun {
        val tracked = TrackedPieces()
        val pieces = script.pieces
        val pieceSize = pieces.first().length.toLong()
        val window = if (script.at == AnswerAt.WhileAWriteWaits) pieceSize else 1L shl 16
        val rig = Rig(hello = settings(0x4 to window) + settingsAck)
        rig.frames()
        val ready = if (script.at == AnswerAt.WithTheLastPiece) pieces.size - 1 else pieces.size
        val content = GatedContent(pieces, tracked, released = ready)
        val (_, events) = rig.open(request(Method.Post, "/", "host" to "h"), content)
        val written = ArrayList<Frame>()
        written += rig.frames()
        val first = script.answer.length / 2
        val head = headers(1, 0, status(script.status.toString())) + data(1, script.answer.substring(0, first))
        val last =
            data(1, script.answer.substring(first), END_STREAM) +
                if (script.after == AfterAnswer.StopsReading) frame(RST_STREAM, 0, 1, int32(0)) else ByteArray(0)

        if (script.at == AnswerAt.WithTheLastPiece) content.releaseAll()
        // The answer is read in the turn that would write the last piece, before it.
        rig.h.feed(buffer(head))
        val heardBeforeRoom = events.finalStatus != 0
        // The room opens after the head, unless the server asks for no more content: then only after its whole answer and stop.
        val opens = script.at == AnswerAt.WhileAWriteWaits
        if (opens && script.after == AfterAnswer.Nothing) rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(1L shl 16)))
        written += rig.frames()
        val mid = seen(written)
        rig.feed(last)
        if (opens && script.after == AfterAnswer.StopsReading) rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(1L shl 16)))
        written += rig.frames()
        val reusable =
            rig.client.send(request(Method.Get, "/next", "host" to "h"), MessageContent.None, Recorded(rig.log, "next")).fold(
                { true },
                { false },
                { false },
            )
        val peerGot = written.filter { it.type == DATA && it.stream == 1 }.joinToString("") { it.payload.decodeToString() }
        val heard =
            if (events.finalStatus ==
                0
            ) {
                AppHeard.Silent
            } else {
                AppHeard.Answered(Heard.Answer(events.finalStatus, events.body.toString()))
            }
        return EarlyAnswerRun(
            heard = heard,
            answeredWhile = if (heardBeforeRoom) AnsweredWhile.WritesHeld else AnsweredWhile.AfterRoomOpened,
            peerGot = peerGot,
            contentEnd = content.end,
            peerSaw = seen(written),
            peerSawMidAnswer = mid,
            connection = if (reusable) ConnectionAfter.CarriesNext else ConnectionAfter.Ended,
            writerSaw = WriterSaw.NotAsked,
            buffersOut = tracked.out + tracked.freedTwice,
        )
    }

    /** One call through the client's lane: the response is fed as frames a turn at a time. */
    override suspend fun call(script: CallScript): CallRun {
        val tracked = TrackedPieces()
        val rig = Rig()
        rig.frames()
        val upload = script.upload
        val request =
            if (upload.isEmpty()) request(Method.Get, "/", "host" to "h") else request(Method.Post, "/", "host" to "h")
        val content = if (upload.isEmpty()) MessageContent.None else GatedContent(listOf(upload), tracked, released = 1)
        val events = HeardCall()
        check(rig.client.start(request, content, events) == LaneStart.Started)
        val written = ArrayList<Frame>()
        written += rig.frames()
        for (code in script.interim) {
            rig.feed(headers(1, 0, status(code.toString())))
            written += rig.frames()
        }
        rig.feed(headers(1, 0, status(script.status.toString())))
        for ((i, piece) in script.body.withIndex()) {
            if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                rig.feed(data(1, piece.take(1)) + frame(RST_STREAM, 0, 1, int32(2)))
                break
            }
            val last = i == script.body.lastIndex && script.trailers.isEmpty()
            rig.feed(data(1, piece, if (last) END_STREAM else 0))
        }
        if (script.end == ResponseEnd.Whole && script.trailers.isNotEmpty()) {
            rig.feed(headers(1, END_STREAM, *script.trailers.map { literal(it.first, it.second) }.toTypedArray()))
        }
        written += rig.frames()
        val peerGot = written.filter { it.type == DATA && it.stream == 1 }.joinToString("") { it.payload.decodeToString() }
        return events.toRun(peerGot = peerGot, buffersOut = tracked.out + tracked.freedTwice)
    }

    private fun seen(frames: List<Frame>): PeerSaw =
        when {
            frames.any { it.type == RST_STREAM && it.stream == 1 && it.int(0) == 0L } -> PeerSaw.StoppedNoError
            frames.any { it.stream == 1 && it.flags and END_STREAM != 0 && (it.type == DATA || it.type == HEADERS) } -> PeerSaw.Whole
            else -> PeerSaw.StillOpen
        }
}
