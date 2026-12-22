@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.PeerSees
import com.ditchoom.http.h3.TrackingBuffers
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.http.testkit.client.AfterAnswer
import com.ditchoom.http.testkit.client.AnswerAt
import com.ditchoom.http.testkit.client.AnsweredWhile
import com.ditchoom.http.testkit.client.AppHeard
import com.ditchoom.http.testkit.client.ConnectionAfter
import com.ditchoom.http.testkit.client.ContentEnd
import com.ditchoom.http.testkit.client.EarlyAnswerRig
import com.ditchoom.http.testkit.client.EarlyAnswerRun
import com.ditchoom.http.testkit.client.EarlyAnswerScript
import com.ditchoom.http.testkit.client.PeerSaw
import com.ditchoom.http.testkit.client.WriterSaw
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The HTTP/3 client over a scripted QUIC connection: the request stream is fed by the row, the write that waits is held at the send fake. */
class H3EarlyAnswerRig : EarlyAnswerRig {
    override val version: HttpVersion = HttpVersion.Http3

    override suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun =
        coroutineScope {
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
            val pieces = script.pieces
            val pieceMemory = TrackingBuffers()
            val holding = script.at != AnswerAt.AfterTheLastPiece
            val room = CompletableDeferred<Unit>()
            if (holding) {
                // The head and the pieces before the held one go; that write waits for room. There is no turn to share in HTTP/3, so
                // the last piece is held in its write the same way: the answer then reaches the client with that write in flight.
                request.send.gateAfterValues = if (script.at == AnswerAt.WhileAWriteWaits) 2 else pieces.size
                request.send.writeGate = room
            }
            var writerSaw: WriterSaw = WriterSaw.NotAsked
            val upload =
                async {
                    http3.request(Method.Post, Authority("h.test"), RequestTarget("/up")) {
                        for (piece in pieces) {
                            val buffer = pieceMemory.allocate(piece.length.bytes)
                            buffer.writeText(piece)
                            buffer.resetForRead()
                            try {
                                write(buffer).fold({ }, { end ->
                                    if (writerSaw ==
                                        WriterSaw.NotAsked
                                    ) {
                                        writerSaw = WriterSaw.Told(end as End)
                                    }
                                })
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                writerSaw = WriterSaw.Cancelled
                                throw e
                            } finally {
                                // The chunk stays the caller's (it is read in place): the app gives it back, and the library must not.
                                buffer.freeNativeMemory()
                            }
                        }
                    }
                }
            if (holding) request.send.gateReached.await() else wire.sendingOver.await()
            val first = script.answer.length / 2
            wire.push(H3Wire.headers(":status" to script.status.toString()) + H3Wire.data(script.answer.substring(0, first)))
            // An error status is the app's at once: the call returns while the write still waits (it never would if the connection did not
            // answer early). Any other status is returned once the content is out, which needs the room that opens below.
            if (holding && stopsRequestContent(script.status)) upload.await()
            val heardBeforeRoom = upload.isCompleted
            val mid = seen(wire)
            val stops = script.after == AfterAnswer.StopsReading
            if (!stops) room.complete(Unit)
            val last = H3Wire.data(script.answer.substring(first))
            wire.push(last)
            wire.finish()
            if (stops) {
                // STOP_SENDING(H3_NO_ERROR) with the answer: the write that was waiting is refused when it gets room.
                request.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(Http3ErrorCode.NO_ERROR))
                room.complete(Unit)
            }
            val response = upload.await()
            val body =
                response.body
                    .retainAll(64.MiB)
                    .orReturn { throw AssertionError("body: $it") }
                    .use { it.contiguous().let { all -> all.readText(all.remaining()) } }
            val status = response.status.code
            response.close()
            // The connection takes the next request: a request that cannot start would throw here, and fail the row with that.
            http3
                .request(
                    com.ditchoom.http.h3.client
                        .Http3Request(Method.Get, Authority("h.test"), RequestTarget("/next")),
                ).close()
            EarlyAnswerRun(
                heard = AppHeard.Answered(Heard.Answer(status, body)),
                answeredWhile = if (heardBeforeRoom) AnsweredWhile.WritesHeld else AnsweredWhile.AfterRoomOpened,
                peerGot = wire.content(),
                contentEnd = if (wire.finished) ContentEnd.Finished else ContentEnd.Open,
                peerSaw = seen(wire),
                peerSawMidAnswer = mid,
                connection = ConnectionAfter.CarriesNext,
                writerSaw = writerSaw,
                buffersOut = pieceMemory.live.size + pieceMemory.freedTwice,
            )
        }

    private fun seen(wire: PushedStream): PeerSaw =
        when {
            wire.resetCode == Http3ErrorCode.NO_ERROR -> PeerSaw.StoppedNoError
            wire.finished -> PeerSaw.Whole
            else -> PeerSaw.StillOpen
        }
}
