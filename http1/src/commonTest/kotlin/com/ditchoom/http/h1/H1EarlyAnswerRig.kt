@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.testkit.client.AfterAnswer
import com.ditchoom.http.testkit.client.AnswerAt
import com.ditchoom.http.testkit.client.AnsweredWhile
import com.ditchoom.http.testkit.client.AppHeard
import com.ditchoom.http.testkit.client.CallRun
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.ConnectionAfter
import com.ditchoom.http.testkit.client.ContentEnd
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
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.view

/** What the app's side of one exchange heard. */
private class Heard1 : ResponseEvents<ReceivedResponse> {
    var status = 0
    val body = StringBuilder()
    var ended = 0

    override fun head(response: ReceivedResponse) {
        if (response.status.code >= 200) status = response.status.code
    }

    override fun piece(content: ByteSegments) {
        body.append(content.view().let { it.readText(it.remaining()) })
        content.close()
    }

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        ended++
    }
}

/** The HTTP/1.1 client machine on a scripted link: the link's room is the head and the first piece, until the row opens more. */
class H1EarlyAnswerRig : HttpClientRig {
    override val version: HttpVersion = HttpVersion.Http11

    private fun head(total: Int) = requestHead(Method.Post, "/up", "host" to "h", "content-length" to total.toString())

    // The bytes of the request head alone.
    private fun headBytes(total: Int): Int {
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(head(total), GatedContent(listOf("x"), TrackedPieces(), released = 0), Heard1())
        val h = MachineHarness(client)
        h.room(4096)
        return h.written().length
    }

    override suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun {
        val tracked = TrackedPieces()
        val pieces = script.pieces
        val total = pieces.sumOf { it.length }
        val ready = if (script.at == AnswerAt.WithTheLastPiece) pieces.size - 1 else pieces.size
        val content = GatedContent(pieces, tracked, released = ready)
        val events = Heard1()
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(head(total), content, events)
        val h = MachineHarness(client)
        val opening = script.at == AnswerAt.WhileAWriteWaits
        h.room(if (opening) headBytes(total) + pieces.first().length else 1 shl 16)
        val out = StringBuilder()
        var closed = false

        fun take() {
            val hex = h.writtenHex()
            if (hex.contains("|Finished|")) closed = true
            val clean = hex.replace(Regex("""\|[A-Za-z]+\|"""), "")
            for (i in clean.indices step 2) out.append(clean.substring(i, i + 2).toInt(16).toChar())
        }
        take()
        val first = script.answer.length / 2
        val answerHead = "HTTP/1.1 ${script.status} X\r\ncontent-length: ${script.answer.length}\r\n\r\n${script.answer.substring(
            0,
            first,
        )}"
        if (script.at == AnswerAt.WithTheLastPiece) content.releaseAll()
        h.feed(wire(answerHead))
        val heardBeforeRoom = events.status != 0
        if (opening && script.after == AfterAnswer.Nothing) h.room(1 shl 16)
        take()
        val mid = seen(closed, content.end == ContentEnd.Finished)
        val rest = wire(script.answer.substring(first))
        if (script.after == AfterAnswer.StopsReading) h.feed(rest, Mark.Finished) else h.feed(rest)
        if (opening && script.after == AfterAnswer.StopsReading && !h.isEnded) h.room(1 shl 16)
        take()
        val reusable = client.readiness() == Begun.Started
        h.assertNothingKept()
        val sent = out.toString().substringAfter("\r\n\r\n", "")
        return EarlyAnswerRun(
            heard = if (events.status == 0) AppHeard.Silent else AppHeard.Answered(Heard.Answer(events.status, events.body.toString())),
            answeredWhile = if (heardBeforeRoom) AnsweredWhile.WritesHeld else AnsweredWhile.AfterRoomOpened,
            peerGot = sent,
            contentEnd = content.end,
            peerSaw = seen(closed, content.end == ContentEnd.Finished),
            peerSawMidAnswer = mid,
            connection = if (reusable) ConnectionAfter.CarriesNext else ConnectionAfter.Ended,
            writerSaw = WriterSaw.NotAsked,
            buffersOut = tracked.out + tracked.freedTwice,
        )
    }

    /** One call through the client's lane: the response is fed a turn at a time, as bytes the link read. */
    override suspend fun call(script: CallScript): CallRun {
        val tracked = TrackedPieces()
        val upload = script.upload
        val request =
            if (upload.isEmpty()) {
                requestHead(Method.Get, "/", "host" to "h")
            } else {
                requestHead(Method.Post, "/up", "host" to "h", "content-length" to upload.length.toString())
            }
        val content = if (upload.isEmpty()) MessageContent.None else GatedContent(listOf(upload), tracked, released = 1)
        val events = HeardCall()
        val client = H1Client(H1Settings.Default, testMemory)
        check(client.start(request, content, events) == LaneStart.Started)
        val h = MachineHarness(client)
        h.room(1 shl 16)
        val out = StringBuilder()

        fun take() {
            val clean = h.writtenHex().replace(Regex("""\|[A-Za-z]+\|"""), "")
            for (i in clean.indices step 2) out.append(clean.substring(i, i + 2).toInt(16).toChar())
        }
        take()
        for (code in script.interim) {
            h.feed(wire("HTTP/1.1 $code X\r\n\r\n"))
            take()
        }
        val chunked = script.trailers.isNotEmpty()
        val total = script.body.sumOf { it.length }
        val head =
            if (chunked) {
                "HTTP/1.1 ${script.status} X\r\ntransfer-encoding: chunked\r\n\r\n"
            } else {
                "HTTP/1.1 ${script.status} X\r\ncontent-length: $total\r\n\r\n"
            }
        h.feed(wire(head))
        for ((i, piece) in script.body.withIndex()) {
            if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                h.feed(wire(if (chunked) "${piece.length.toString(16)}\r\n${piece.take(1)}" else piece.take(1)), Mark.Finished)
                break
            }
            h.feed(wire(if (chunked) "${piece.length.toString(16)}\r\n$piece\r\n" else piece))
        }
        if (script.end == ResponseEnd.Whole && chunked) {
            h.feed(wire("0\r\n" + script.trailers.joinToString("") { "${it.first}: ${it.second}\r\n" } + "\r\n"))
        }
        take()
        h.assertNothingKept()
        return events.toRun(peerGot = out.toString().substringAfter("\r\n\r\n", ""), buffersOut = tracked.out + tracked.freedTwice)
    }

    private fun seen(
        closed: Boolean,
        finished: Boolean,
    ): PeerSaw =
        when {
            closed -> PeerSaw.ClosedConnection
            finished -> PeerSaw.Whole
            else -> PeerSaw.StillOpen
        }
}
