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
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A request stream the test feeds: reads wait until a chunk is pushed, and what the client wrote, reset and finished is kept. */
private class PushedStream :
    OwnedStream,
    PeerSees {
    private val inbound = Channel<Outcome<ReadBuffer>>(Channel.UNLIMITED)
    val written = mutableListOf<Int>()
    var resetCode: Long? = null
    var finished = false
    override val isOpen: Boolean get() = true
    override val readPolicy: Deadline = Deadline.Within(15.seconds)
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    fun push(bytes: List<Int>) {
        inbound.trySend(H3Wire.chunk(bytes))
    }

    fun finish() {
        inbound.trySend(Outcome.failed(End.PeerFinished))
    }

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = inbound.receive()

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val n = buffer.remaining()
        repeat(n) { written += buffer.readByte().toInt() and 0xFF }
        return WriteResult.Wrote.of(n, 0)
    }

    override fun written(
        bytes: ReadBuffer,
        fin: Boolean,
    ) {
        repeat(bytes.remaining()) { written += bytes.readByte().toInt() and 0xFF }
        if (fin) finished = true
    }

    override fun finished() {
        finished = true
    }

    override fun reset(code: Long) {
        resetCode = code
    }

    override suspend fun close() = Unit

    /** The payloads of the DATA frames written, in order: the request's content as the server received it. */
    fun content(): String {
        val out = StringBuilder()
        var at = 0

        fun varint(): Long {
            val first = written[at++]
            var value = (first and 0x3F).toLong()
            repeat((1 shl (first ushr 6)) - 1) { value = (value shl 8) or written[at++].toLong() }
            return value
        }
        while (at < written.size) {
            val type = varint()
            val length = varint().toInt()
            if (type == 0L) for (i in 0 until length) out.append(written[at + i].toChar())
            at += length
        }
        return out.toString()
    }
}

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
            if (holding) request.send.gateReached.await() else delay(10.milliseconds)
            val first = script.answer.length / 2
            wire.push(H3Wire.headers(":status" to script.status.toString()) + H3Wire.data(script.answer.substring(0, first)))
            // A row that has the answer at once (an error status) hears it here; the others are held until the content is out.
            delay(10.milliseconds)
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
            val reusable =
                try {
                    http3
                        .request(
                            com.ditchoom.http.h3.client
                                .Http3Request(Method.Get, Authority("h.test"), RequestTarget("/next")),
                        ).let {
                            it.close()
                            true
                        }
                    // swallowed-cause-ok: a connection that cannot take the next request is reported as not reusable
                } catch (_: Exception) {
                    false
                }
            EarlyAnswerRun(
                heard = AppHeard.Answered(Heard.Answer(status, body)),
                answeredWhile = if (heardBeforeRoom) AnsweredWhile.WritesHeld else AnsweredWhile.AfterRoomOpened,
                peerGot = wire.content(),
                contentEnd = if (wire.finished) ContentEnd.Finished else ContentEnd.Open,
                peerSaw = seen(wire),
                peerSawMidAnswer = mid,
                connection = if (reusable) ConnectionAfter.CarriesNext else ConnectionAfter.Ended,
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
