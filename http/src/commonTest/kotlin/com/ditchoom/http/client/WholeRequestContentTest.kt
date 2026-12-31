@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BegunCall
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Versions
import com.ditchoom.io.testkit.contract.MessageShape
import com.ditchoom.io.testkit.contract.writeMessage
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.TransferTotal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A server reads the end of a request's content after whole messages only, however the application handed them over. The connection is a
 * scripted one that takes one piece at a time, when the test says so: a message longer than a piece is half out in between.
 */
class WholeRequestContentTest {
    private class OnePieceAtATime :
        ClientConnector,
        ClientConnection {
        /** What went: a letter for each piece of one, then `.` for the end, or `!` for a call that was left. */
        val wire = StringBuilder()
        private var bytes = 0L
        val sent: Long get() = bytes
        private val begun = CompletableDeferred<Pair<MessageContent, CallEvents>>()
        private val over = CompletableDeferred<Failure>()
        val isOver: Boolean get() = wire.endsWith('.') || wire.endsWith('!')

        override val version: HttpVersion get() = HttpVersion.Http3
        override val standing: ConnectionStanding get() = ConnectionStanding.Open

        override suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent> = Outcome.ok(this)

        override fun begin(
            request: RequestHead,
            content: MessageContent,
            events: CallEvents,
        ): BegunCall {
            events.started()
            begun.complete(content to events)
            return object : BegunCall {
                override fun contentReady() = Unit

                override fun leave() {
                    if (isOver) return
                    wire.append('!')
                    content.gone(End.WeReset(RawCode(0)))
                    events.ended(End.WeReset(RawCode(0)), Fields.Empty)
                }
            }
        }

        /** Takes the next piece, or the end, when there is one. */
        suspend fun takeOne() {
            val (content, _) = begun.await()
            if (isOver) return
            var room = true
            content.writeTo(
                object : ContentOutlet {
                    override fun piece(piece: ByteSegments): Put {
                        if (!room) return Put.Full
                        room = false
                        piece.forEachRun { run ->
                            bytes += run.remaining()
                            while (run.hasRemaining()) {
                                val letter = run.readByte().toInt().toChar()
                                if (wire.lastOrNull() != letter) wire.append(letter)
                            }
                        }
                        piece.close()
                        return Put.Taken
                    }

                    override fun finish(trailers: Fields): Put {
                        wire.append('.')
                        return Put.Taken
                    }
                },
            )
        }

        override fun letGo(lent: ReadBuffer) = Unit

        override suspend fun drain() = abort()

        override fun abort() = over.complete(End.WeFinished).let { }

        override suspend fun awaitEnd(): Failure = over.await()
    }

    /** The content [write] makes, sent until its end or until the call is left; [aPieceWent] is told of the first piece. */
    private suspend fun TestScope.sent(
        aPieceWent: CompletableDeferred<Unit> = CompletableDeferred(),
        write: suspend RequestBody.() -> Unit,
    ): OnePieceAtATime {
        val server = OnePieceAtATime()
        val rig = ClientRig { it.withConnector(server).withVersions(Versions.Http3First) }
        val content = HttpContent.streamed("text/plain", TransferTotal.Unknown, write)
        val call = async { rig.http.send(HttpRequest.of(Method.Post, "https://a.test/up").withContent(content)) { } }
        var turns = 0
        while (!server.isOver) {
            check(turns++ < TURNS) { "no end after ${server.wire}, ${server.sent} bytes" }
            runCurrent()
            server.takeOne()
            if (server.sent > 0) aPieceWent.complete(Unit)
        }
        call.cancelAndJoin()
        rig.cut()
        return server
    }

    @Test
    fun aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() =
        runTest {
            for (shape in MessageShape.entries) {
                val server =
                    sent {
                        coroutineScope {
                            val writing = async(start = CoroutineStart.UNDISPATCHED) { writeMessage('a', LONG.bytes, shape) }
                            closeWrite().fold({ }, { error("$it") })
                            writing.await().fold({ }, { error("$it") })
                        }
                    }
                assertEquals("a." to LONG.toLong(), server.wire.toString() to server.sent, "$shape")
            }
        }

    @Test
    fun twoLongWritesDoNotMix() =
        runTest {
            for (shape in MessageShape.entries) {
                val server =
                    sent {
                        coroutineScope {
                            for (letter in "ab") {
                                launch(
                                    start = CoroutineStart.UNDISPATCHED,
                                ) { writeMessage(letter, LONG.bytes, shape).fold({ }, { error("$it") }) }
                            }
                        }
                    }
                assertEquals("ab." to 2L * LONG, server.wire.toString() to server.sent, "$shape")
            }
        }

    /** Either the rest of the message still goes, or the call is left: the server never reads an end after a part. */
    @Test
    fun aFinishAfterACancelledWriteNeverEndsAPartOfTheContent() =
        runTest {
            for (shape in MessageShape.entries) {
                val aPieceWent = CompletableDeferred<Unit>()
                val server =
                    sent(aPieceWent) {
                        coroutineScope {
                            val writing =
                                launch(start = CoroutineStart.UNDISPATCHED) { writeMessage('a', LONG.bytes, shape).fold({ }, { }) }
                            aPieceWent.await()
                            writing.cancelAndJoin()
                        }
                    }
                if (server.wire.endsWith('.')) assertEquals(LONG.toLong(), server.sent, "$shape: a clean end after a part")
            }
        }

    private companion object {
        const val LONG = 256 * 1024
        const val TURNS = 10_000
    }
}
