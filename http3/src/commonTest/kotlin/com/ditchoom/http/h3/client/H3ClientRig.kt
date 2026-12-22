@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.http.testkit.client.AfterAnswer
import com.ditchoom.http.testkit.client.AnswerAt
import com.ditchoom.http.testkit.client.AnsweredWhile
import com.ditchoom.http.testkit.client.AppHeard
import com.ditchoom.http.testkit.client.CallRun
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.ConnectionAfter
import com.ditchoom.http.testkit.client.ContentSender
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
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope

/** What the events of one exchange let the rig wait for, without a delay: its final head, and its end. */
internal class SignalledCall(
    val heard: HeardCall = HeardCall(),
) : ResponseEvents<ReceivedHead> {
    val finalHead = CompletableDeferred<Int>()
    val ended = CompletableDeferred<End>()

    override fun head(response: ReceivedHead) {
        heard.head(response)
        if (response.status.code >= 200) finalHead.complete(response.status.code)
    }

    override fun piece(content: ByteSegments) = heard.piece(content)

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        heard.ended(end, trailers)
        ended.complete(end)
    }
}

/** The HTTP/3 lane on a scripted QUIC connection: the request stream is fed by the row, and what the client wrote is kept. */
class H3ClientRig : HttpClientRig {
    override val version: HttpVersion = HttpVersion.Http3
    override val sender: ContentSender = ContentSender.Pulled

    private fun head(
        method: Method,
        target: String,
    ): RequestHead {
        val list = FieldList(BufferFactory.managed())
        list.add(FieldName("host"), "h.test")
        return RequestHead(method, RequestTarget(target), HttpVersion.Http3, list)
    }

    private class Setup(
        val wire: PushedStream,
        val request: FakeStream,
        val lane: Http3Lane,
    )

    private suspend fun <R> CoroutineScope.withLane(block: suspend (Setup) -> R): R {
        val wire = PushedStream()
        val next = PushedStream()
        next.push(H3Wire.headers(":status" to "200"))
        next.finish()
        val request = FakeStream(0, wire)
        val connection =
            FakeQuicConnection(
                ArrayDeque(uniSinks(*clientUniIds)),
                incoming = listOf(H3Wire.control(3)),
                bidi = ArrayDeque(listOf(request, FakeStream(4, next))),
            )
        val http3 = bootstrapClient(this, connection, TransportConfig.Default.leaked())
        return block(Setup(wire, request, Http3Lane(http3, this)))
    }

    override suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun =
        coroutineScope {
            withLane { s ->
                val tracked = TrackedPieces()
                val pieces = script.pieces
                val holding = script.at != AnswerAt.AfterTheLastPiece
                val room = CompletableDeferred<Unit>()
                if (holding) {
                    // The head and the pieces before the held one go; that write waits for room. HTTP/3 has no turn to share, so the
                    // last piece is held in its write the same way: the answer then reaches the client with that write in flight.
                    s.request.send.gateAfterValues = if (script.at == AnswerAt.WhileAWriteWaits) 2 else pieces.size
                    s.request.send.writeGate = room
                }
                val content = GatedContent(pieces, tracked)
                val events = SignalledCall()
                check(s.lane.start(head(Method.Post, "/up"), content, events) == LaneStart.Started)
                if (holding) {
                    s.request.send.gateReached
                        .await()
                } else {
                    s.wire.sendingOver.await()
                }
                val first = script.answer.length / 2
                s.wire.push(H3Wire.headers(":status" to script.status.toString()) + H3Wire.data(script.answer.substring(0, first)))
                // The final head is the app's as it is read, whatever the status and whatever the write still waits for.
                events.finalHead.await()
                // An error status stops the content: that exchange ends its sending side with H3_NO_ERROR, which the stream sees at once.
                if (holding && stopsRequestContent(script.status)) s.wire.sendingOver.await()
                val mid = seen(s.wire)
                val stops = script.after == AfterAnswer.StopsReading
                if (!stops) room.complete(Unit)
                s.wire.push(H3Wire.data(script.answer.substring(first)))
                s.wire.finish()
                if (stops) {
                    // STOP_SENDING(H3_NO_ERROR) with the answer: the write that was waiting is refused when it gets room.
                    s.request.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(Http3ErrorCode.NO_ERROR))
                    room.complete(Unit)
                }
                events.ended.await()
                if (!stops && !stopsRequestContent(script.status)) s.wire.sendingOver.await()
                val next = SignalledCall()
                val reusable = s.lane.start(head(Method.Get, "/next"), MessageContent.None, next) == LaneStart.Started
                next.ended.await()
                val run = events.heard.toRun(peerGot = s.wire.content(), buffersOut = tracked.out + tracked.freedTwice)
                val status = events.finalHead.await()
                EarlyAnswerRun(
                    heard = AppHeard.Answered(Heard.Answer(status, run.body)),
                    answeredWhile = AnsweredWhile.WritesHeld,
                    peerGot = run.peerGot,
                    contentEnd = content.end,
                    peerSaw = seen(s.wire),
                    peerSawMidAnswer = mid,
                    connection = if (reusable) ConnectionAfter.CarriesNext else ConnectionAfter.Ended,
                    writerSaw = WriterSaw.NotAsked,
                    buffersOut = run.buffersOut,
                )
            }
        }

    override suspend fun call(script: CallScript): CallRun =
        coroutineScope {
            withLane { s ->
                val tracked = TrackedPieces()
                val upload = script.upload
                val content = if (upload.isEmpty()) MessageContent.None else GatedContent(listOf(upload), tracked)
                val events = SignalledCall()
                val method = if (upload.isEmpty()) Method.Get else Method.Post
                check(s.lane.start(head(method, "/"), content, events) == LaneStart.Started)
                for (code in script.interim) s.wire.push(H3Wire.headers(":status" to code.toString()))
                s.wire.push(H3Wire.headers(":status" to script.status.toString()))
                for ((i, piece) in script.body.withIndex()) {
                    if (script.end == ResponseEnd.CutMidBody && i == script.body.lastIndex) {
                        s.wire.push(H3Wire.data(piece.take(1)))
                        s.wire.resetByPeer(Http3ErrorCode.INTERNAL_ERROR)
                        break
                    }
                    s.wire.push(H3Wire.data(piece))
                }
                if (script.end == ResponseEnd.Whole) {
                    if (script.trailers.isNotEmpty()) {
                        s.wire.push(H3Wire.headers(*script.trailers.toTypedArray()))
                    }
                    s.wire.finish()
                }
                events.ended.await()
                if (upload.isNotEmpty()) s.wire.sendingOver.await()
                events.heard.toRun(peerGot = s.wire.content(), buffersOut = tracked.out + tracked.freedTwice)
            }
        }

    private fun seen(wire: PushedStream): PeerSaw =
        when {
            wire.resetCode == Http3ErrorCode.NO_ERROR -> PeerSaw.StoppedNoError
            wire.finished -> PeerSaw.Whole
            else -> PeerSaw.StillOpen
        }
}
