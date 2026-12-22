@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Redirects
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpFailed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.ClientRig
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.get
import com.ditchoom.http.client.send
import com.ditchoom.http.h2.client.Frame
import com.ditchoom.http.h2.client.Http2Peer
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
import com.ditchoom.http.testkit.client.HttpClientRig
import com.ditchoom.http.testkit.client.InterimsHeard
import com.ditchoom.http.testkit.client.PeerSaw
import com.ditchoom.http.testkit.client.ResponseEnd
import com.ditchoom.http.testkit.client.WriterSaw
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/**
 * The public client on a link the test plays the server on, in either version: its room (HTTP/1.1) or its stream window (HTTP/2) holds
 * the writer back where a row wants a write to wait.
 */
internal class ScriptedClientRig(
    override val version: HttpVersion,
    private val test: TestScope,
) : HttpClientRig {
    override val interims: InterimsHeard get() = InterimsHeard.None

    private val origin = if (version == HttpVersion.Http2) ClientRig.A else ClientRig.PLAIN
    private val url = Url(origin.toString() + "/up")

    /** The server's side of one link, in the version's own bytes. */
    private inner class Server(
        val link: MachineHarness,
    ) {
        private val peer = Http2Peer(link)
        private val frames = ArrayList<Frame>()
        private val text = StringBuilder()
        private var finished = false
        private val two = version == HttpVersion.Http2

        fun hello(window: Long) = if (two) peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to window) else Unit

        fun opens(bytes: Int) = if (two) peer.windowUpdate(1, bytes) else link.room(bytes)

        fun look() {
            if (two) {
                frames += peer.frames()
                return
            }
            val hex = link.writtenHex()
            if ("|Finished|" in hex) finished = true
            val clean = hex.replace(Regex("""\|[A-Za-z]+\|"""), "")
            for (i in clean.indices step 2) text.append(clean.substring(i, i + 2).toInt(16).toChar())
        }

        fun interim(code: Int) = if (two) peer.interim(1, code) else link.feed("HTTP/1.1 $code X\r\n\r\n")

        fun head(
            status: Int,
            length: Int,
            chunked: Boolean = false,
        ) = when {
            two -> peer.head(1, status)
            chunked -> link.feed("HTTP/1.1 $status X\r\ntransfer-encoding: chunked\r\n\r\n")
            else -> link.feed("HTTP/1.1 $status X\r\ncontent-length: $length\r\n\r\n")
        }

        fun body(
            piece: String,
            last: Boolean,
            chunked: Boolean = false,
        ) = when {
            two -> peer.data(1, piece, end = last)
            chunked -> link.feed("${piece.length.toString(16)}\r\n$piece\r\n")
            else -> link.feed(piece)
        }

        fun trailers(fields: List<Pair<String, String>>) =
            if (two) {
                peer.trailers(1, *fields.toTypedArray())
            } else {
                link.feed("0\r\n" + fields.joinToString("") { "${it.first}: ${it.second}\r\n" } + "\r\n")
            }

        /** The peer ends the exchange part way: a reset, or a connection that ends. */
        fun cuts() = if (two) peer.rst(1, Http2Peer.INTERNAL_ERROR) else link.finish()

        /** The peer reads no more of the request. */
        fun stops() =
            when {
                two -> peer.rst(1, 0)
                // It may have closed as the answer ended: there is nobody left to stop.
                link.isEnded -> Unit
                else -> link.finish()
            }

        fun got(): String =
            if (two) {
                frames.filter { it.type == Http2Peer.DATA && it.stream == 1 }.joinToString("") { it.text() }
            } else {
                text.toString().substringAfter("\r\n\r\n", "")
            }

        fun saw(expected: Int): PeerSaw =
            when {
                two && frames.any { it.type == Http2Peer.RST_STREAM && it.stream == 1 && it.code == 0L } -> PeerSaw.StoppedNoError
                two && frames.any { it.stream == 1 && it.endStream } -> PeerSaw.Whole
                !two && (finished || link.isEnded) -> PeerSaw.ClosedConnection
                !two && got().length == expected -> PeerSaw.Whole
                else -> PeerSaw.StillOpen
            }
    }

    override suspend fun call(script: CallScript): CallRun {
        val rig = ClientRig()
        val side = ClientSide(rig.http)
        val call = test.async { side.call(url, script) }
        test.runCurrent()
        val server = Server(rig.link(origin))
        server.hello(1L shl 16)
        test.runCurrent()
        server.look()
        for (code in script.interim) server.interim(code)
        val chunked = script.trailers.isNotEmpty()
        server.head(script.status, script.body.sumOf { it.length }, chunked)
        for ((i, piece) in script.body.withIndex()) {
            val last = i == script.body.lastIndex
            if (last && script.end == ResponseEnd.CutMidBody) {
                server.body(piece.take(1), last = false)
                server.cuts()
                break
            }
            server.body(piece, last && !chunked, chunked)
        }
        if (chunked && script.end == ResponseEnd.Whole) server.trailers(script.trailers)
        test.runCurrent()
        server.look()
        val result = call.await()
        val run = side.run(result, server.got(), server.link.keptOutstanding)
        rig.cut()
        return run
    }

    override suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun {
        // The rows ask what a redirect status does to the upload, not where it leads.
        val rig = ClientRig { it.withRedirects(Redirects.Off) }
        val total = script.pieces.sumOf { it.length }
        val waits = script.at == AnswerAt.WhileAWriteWaits
        val lastPiece = CompletableDeferred<Unit>()
        if (script.at != AnswerAt.WithTheLastPiece) lastPiece.complete(Unit)
        var writer: WriterSaw = WriterSaw.NotAsked
        val content =
            HttpContent.streamed("text/plain", TransferTotal.Known(total.bytes)) {
                try {
                    for ((i, piece) in script.pieces.withIndex()) {
                        if (i == script.pieces.lastIndex) lastPiece.await()
                        write { writeText(piece) }.fold({}, {
                            writer = WriterSaw.Told(it as End)
                            return@streamed
                        })
                    }
                    closeWrite().fold({}, { writer = WriterSaw.Told(it as End) })
                } catch (e: kotlinx.coroutines.CancellationException) {
                    writer = WriterSaw.Cancelled
                    throw e
                }
            }
        val call = test.async { rig.http.send(HttpRequest.of(Method.Post, url).withContent(content), Bodies.Text) }
        test.runCurrent()
        val held = waits && version != HttpVersion.Http2
        val server = Server(rig.link(origin, if (held) headBytes(total) + script.pieces.first().length else Int.MAX_VALUE))
        server.hello(
            if (waits) {
                script.pieces
                    .first()
                    .length
                    .toLong()
            } else {
                1L shl 16
            },
        )
        test.runCurrent()
        server.look()
        val first = script.answer.length / 2
        // In one turn of the link with the last piece: the writer is let go, and runs only after the head was read.
        lastPiece.complete(Unit)
        server.head(script.status, script.answer.length)
        // The app hears of a "no" through its writer: the write that waited is over before the room opens.
        if (waits) test.runCurrent()
        val heardBeforeRoom = waits && writer != WriterSaw.NotAsked
        server.body(script.answer.take(first), last = false)
        if (waits && script.after == AfterAnswer.Nothing) server.opens(1 shl 16)
        test.runCurrent()
        server.look()
        val mid = server.saw(total)
        server.body(script.answer.drop(first), last = true)
        if (script.after == AfterAnswer.StopsReading) server.stops()
        test.runCurrent()
        if (waits && script.after == AfterAnswer.StopsReading && !server.link.isEnded) server.opens(1 shl 16)
        test.runCurrent()
        server.look()
        val answer = call.await()
        val heard: AppHeard =
            when (answer) {
                is HttpResult.Success -> AppHeard.Answered(Heard.Answer(answer.status.code, answer.value))
                is HttpFailed -> AppHeard.Answered(Heard.Answer(answer.status.code, answer.content.decodeToString()))
                else -> AppHeard.Silent
            }
        val saw = server.saw(total)
        val got = server.got()
        val kept = server.link.keptOutstanding
        val next = reuses(rig)
        rig.cut()
        return EarlyAnswerRun(
            heard,
            if (heardBeforeRoom) AnsweredWhile.WritesHeld else AnsweredWhile.AfterRoomOpened,
            got,
            if (saw == PeerSaw.Whole) ContentEnd.Finished else ContentEnd.Open,
            saw,
            mid,
            next,
            writer,
            kept,
        )
    }

    /** Whether the next call goes on the same connection. */
    private suspend fun reuses(rig: ClientRig): ConnectionAfter {
        val dials = rig.net(origin).dials
        val next = test.async { rig.http.get(url, Bodies.Discard) }
        test.runCurrent()
        val same = rig.net(origin).dials == dials && rig.net(origin).waiting == 0
        next.cancel()
        test.runCurrent()
        return if (same) ConnectionAfter.CarriesNext else ConnectionAfter.Ended
    }

    /** The bytes of the request's head on the wire. */
    private suspend fun headBytes(total: Int): Int {
        val rig = ClientRig()
        val content = HttpContent.streamed("text/plain", TransferTotal.Known(total.bytes)) { kotlinx.coroutines.awaitCancellation() }
        val call = test.async { rig.http.send(HttpRequest.of(Method.Post, url).withContent(content), Bodies.Text) }
        test.runCurrent()
        val written = rig.link(origin).written()
        call.cancel()
        test.runCurrent()
        rig.cut()
        return written.length
    }
}
