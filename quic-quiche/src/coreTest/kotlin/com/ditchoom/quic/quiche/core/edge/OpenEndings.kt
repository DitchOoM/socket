@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.write
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.bytesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the streams of these endings carry: small, so a packet holds it whole with the FIN. */
private const val TEXT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

/** A send that takes more than the peer's window and the send queue together, so it waits. */
private const val BIG = 256 * 1024

/** The error code the ends of a stream reset or stop with. */
private val CODE = QuicAppErrorCode(77)

private val DEADLINE = Deadline.Within(20.milliseconds)

// ---- what a stream's end does with its two directions ----

/** Sends [TEXT] ending as [end] says; false, with why noted, when the stream took none of it. */
private suspend fun OpenRun.put(
    send: QuicSendStream,
    end: SendEnd = SendEnd.More,
): Boolean = send.write(bytesOf(TEXT), end).fold({ true }, { note("send failed", it).let { false } })

/** One read that takes whatever the stream has; false, with how the stream ended noted, when it gave none. */
private suspend fun OpenRun.take(receive: QuicReceiveStream): Boolean =
    receive.read { skip() }.fold({ true }, { note("read ended", it).let { false } })

/** Reads until the stream gives no more. */
private suspend fun OpenRun.toEnd(receive: QuicReceiveStream) {
    while (take(receive)) Unit
}

/** The client's next bidirectional stream. */
private suspend fun OpenRun.open(): QuicStream = client.open().getOrElse { fail("a stream was not opened: $it") }

private fun QuicIncomingStream.both(): QuicStream = this as QuicStream

/** What both ends do on each bidirectional stream, as the client opens it and the server is handed it. */
private fun symmetric(
    name: String,
    both: suspend OpenRun.(QuicStream) -> Unit,
    allowance: OpenLevel = OpenLevel.Settled,
    options: (QuicClientOptions) -> QuicClientOptions = { it },
): OpenEnding =
    OpenEnding(
        name = name,
        acceptor = OpenServing.Public { both(it.both()) },
        opener = { both(open()) },
        allowance = allowance,
        options = options,
    )

/** Every ending this file knows, one per way a stream can end on an open connection. */
internal object OpenEndings {
    /**
     * The request and its FIN are one frame, and one read takes them together: the stream is over without a second read, so
     * no read ever answers its end. [allowance] says what the client's plain-form list may hold for such streams.
     */
    fun oneRead(allowance: OpenLevel = OpenLevel.Settled) =
        symmetric("data and FIN taken by one read{}", { s ->
            put(s.send, SendEnd.Finish)
            take(s.receive)
        }, allowance)

    /** The data is read and answered before our FIN goes, so the peer's FIN comes in a packet of its own. */
    val finLater =
        symmetric("FIN in a later packet than the data", { s ->
            put(s.send)
            take(s.receive)
            s.send.closeWrite()
            toEnd(s.receive)
        })

    /** A first read leaves most of the bytes in the stream's buffer; the next read takes them. */
    val keepThenTake =
        symmetric("read{} keeps bytes, a later read takes them", { s ->
            put(s.send, SendEnd.Finish)
            s.receive.read(atLeast = 1) { skip(16) }.fold({ }, { note("first read ended", it) })
            toEnd(s.receive)
        })

    val decoder =
        symmetric("receive(decoder)", { s ->
            s.send.write("hello", TextCodec, SendEnd.Finish).fold({ }, { note("send failed", it) })
            s.receive.read(TextCodec) { text: String -> text }.fold({ }, { note("receive ended", it) })
            s.receive.read(TextCodec) { text: String -> text }.fold({ note("a second message") }, { note("receive ended", it) })
        })

    val each =
        symmetric("readEach", { s ->
            put(s.send, SendEnd.Finish)
            note("readEach ended: ${s.receive.readEach { skip() }}")
        })

    /** The deprecated `read()`: its buffer is the caller's to free, and each read here frees it. */
    val deprecatedRead =
        OpenEnding(
            name = "the deprecated read()",
            acceptor = OpenServing.Legacy { legacy(it) },
            opener = { legacy(clientCore.openStream()) },
        )

    private suspend fun OpenRun.legacy(stream: QuicByteStream) {
        val request = BufferPool.io.allocate(TEXT.length.bytes)
        request.writeText(TEXT)
        request.resetForRead()
        stream.writeAvailable(request, 10.seconds)
        request.freeIfNeeded()
        (stream as OwnedHalfCloseable).finishWriting()
        while (true) {
            when (val read = stream.read(10.seconds).bufferOrNull()) {
                is ReadBuffer -> read.freeIfNeeded()
                else -> {
                    note("legacy read ended")
                    return
                }
            }
        }
    }

    /** The handler returns without a read: the library completes the stream (stops its receive, finishes its send). */
    val handlerReturnsUnread =
        OpenEnding(
            name = "stream dropped with unread bytes, handler returned",
            acceptor = OpenServing.Public { },
            opener = {
                val s = open()
                put(s.send, SendEnd.Finish)
                toEnd(s.receive)
            },
        )

    /** The server answers, then resets its sending direction: the client reads the data, then the peer's reset. */
    val peerResetSeenByClient =
        OpenEnding(
            name = "peer reset mid-data, seen by the client",
            acceptor =
                OpenServing.Public { incoming ->
                    val s = incoming.both()
                    take(s.receive)
                    put(s.send)
                    s.send.reset(CODE)
                    toEnd(s.receive)
                },
            opener = {
                val s = open()
                put(s.send, SendEnd.Finish)
                toEnd(s.receive)
            },
        )

    /** The client sends, then resets: the server reads the data, then the peer's reset, and answers. */
    val peerResetSeenByServer =
        OpenEnding(
            name = "peer reset mid-data, seen by the server",
            acceptor =
                OpenServing.Public { incoming ->
                    val s = incoming.both()
                    toEnd(s.receive)
                    put(s.send, SendEnd.Finish)
                },
            opener = {
                val s = open()
                put(s.send)
                s.send.reset(CODE)
                toEnd(s.receive)
            },
        )

    /**
     * The client's first streams are answered by the server, and each one's read stays in its block, told in [inHand], until [letGo]. The
     * streams after them are reset by both ends with nothing sent, so no read of theirs is handed bytes.
     */
    fun overlappedThenResets(
        inHand: List<CompletableDeferred<Unit>>,
        letGo: CompletableDeferred<Unit>,
    ) = OpenEnding(
        name = "reads that overlap, then resets",
        acceptor =
            OpenServing.Public { incoming ->
                val s = incoming.both()
                if (take(s.receive)) put(s.send, SendEnd.Finish) else s.send.reset(CODE)
                toEnd(s.receive)
            },
        opener = { i ->
            val s = open()
            if (i < inHand.size) {
                put(s.send, SendEnd.Finish)
                s.receive
                    .read {
                        skip()
                        inHand[i].complete(Unit)
                        letGo.await()
                    }.fold({ }, { note("held read ended", it) })
            } else {
                s.send.reset(CODE)
            }
            toEnd(s.receive)
        },
    )

    /** Every stream is answered and read; the first one's read stays in its block, told in [inHand], until [letGo]. */
    fun oneHeldAndManyRead(
        inHand: CompletableDeferred<Unit>,
        letGo: CompletableDeferred<Unit>,
    ) = OpenEnding(
        name = "one read held while others come and go",
        acceptor =
            OpenServing.Public { incoming ->
                val s = incoming.both()
                toEnd(s.receive)
                put(s.send, SendEnd.Finish)
            },
        opener = { i ->
            val s = open()
            put(s.send, SendEnd.Finish)
            if (i == 0) {
                s.receive
                    .read {
                        skip()
                        inHand.complete(Unit)
                        letGo.await()
                    }.fold({ }, { note("held read ended", it) })
            }
            toEnd(s.receive)
        },
    )

    /** Both ends send and reset their own sending direction, then read what the peer left. */
    val ourReset =
        symmetric("our reset", { s ->
            put(s.send)
            s.send.reset(CODE)
            toEnd(s.receive)
        })

    /** Both ends send and finish, then stop reading what the peer sent. */
    fun ourStop(allowance: OpenLevel = OpenLevel.Settled) =
        symmetric("our stop of reading", { s ->
            put(s.send, SendEnd.Finish)
            s.receive.stop(CODE)
        }, allowance)

    /**
     * A read parks and its caller is cancelled while it waits, before the data and again after it, with the peer's FIN still
     * to come; the stream then goes on and ends as any other.
     */
    val cancelledInRead =
        symmetric("caller cancelled while parked in read", { s ->
            parkedThenCancelled(s.receive, "before the data")
            put(s.send)
            take(s.receive)
            parkedThenCancelled(s.receive, "after the data")
            s.send.closeWrite()
            toEnd(s.receive)
        })

    /** A read that waits for bytes, cancelled once it is parked: the stream is read again afterwards. */
    private suspend fun OpenRun.parkedThenCancelled(
        receive: QuicReceiveStream,
        when_: String,
    ) = coroutineScope {
        val parked = launch(start = CoroutineStart.UNDISPATCHED) { receive.read { skip() } }
        val waiting =
            waitFor(5.seconds) {
                parked.isCompleted ||
                    try {
                        (receive as CoreReceiveStream).inbox().holdNow() is ReadHold.Waiting
                    } catch (notYet: Exception) {
                        false
                    }
            }
        if (!waiting || parked.isCompleted) note("the read did not park, $when_")
        parked.cancelAndJoin()
    }

    /**
     * A send of more than the peer's window and the send queue hold waits; its caller is cancelled while it does. The server
     * holds the stream until then, so the send is cut by the cancellation and not by the peer.
     */
    fun cancelledInSend(allowance: OpenLevel = OpenLevel.Settled) =
        OpenEnding(
            name = "caller cancelled while parked in send",
            acceptor =
                OpenServing.Public { incoming ->
                    val s = incoming.both()
                    withTimeout(10.seconds) { meeting(s.id.id).await() }
                },
            opener = {
                val s = open()
                coroutineScope {
                    val sending =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            val big = BufferPool.io.allocate(BIG.bytes)
                            big.position(BIG)
                            big.resetForRead()
                            try {
                                s.send.write(big, SendEnd.More).fold({ note("the big send completed") }, { note("send failed", it) })
                            } finally {
                                big.freeIfNeeded()
                            }
                        }
                    val queued = waitFor(5.seconds) { sending.isCompleted || (s.send as CoreSendStream).outbox.queuedEver() >= QUEUE_FULL }
                    if (!queued) note("the send queue never filled")
                    sending.cancelAndJoin()
                }
                s.send.reset(CODE)
                s.receive.stop(CODE)
                meeting(s.id.id).complete(Unit)
            },
            options = { it.withFlowControl(it.flowControl.withInitialMaxStreamDataBidiRemote(SMALL_WINDOW.bytes)) },
            allowance = allowance,
        )

    /** A read bounded by a deadline passes it while the peer is silent; the stream is read again and goes on. */
    val deadlinePassed =
        symmetric("read deadline passed", { s ->
            s.receive.read(DEADLINE) { skip() }.fold({ note("a read returned before any send") }, { note("first read ended", it) })
            put(s.send, SendEnd.Finish)
            toEnd(s.receive)
        })

    /** The client sends on a send-only stream; the server reads it, and answers on a send-only stream of its own. */
    val unidirectional =
        OpenEnding(
            name = "unidirectional streams, both ways",
            acceptor =
                OpenServing.Public { incoming ->
                    toEnd(incoming as QuicReceiveStream)
                    val reply = server().openUni().getOrElse { fail("a reply stream was not opened: $it") }
                    put(reply, SendEnd.Finish)
                },
            opener = {
                val s = client.openUni().getOrElse { fail("a send stream was not opened: $it") }
                put(s, SendEnd.Finish)
            },
            clientAcceptor = { incoming -> toEnd(incoming as QuicReceiveStream) },
        )

    /** A stream opened and never written or read, then aborted: its FIN-only frame is all the server sees of it. */
    fun neverUsedAborted(allowance: OpenLevel = OpenLevel.Settled) =
        OpenEnding(
            name = "opened and never used, then closed",
            acceptor =
                OpenServing.Public { incoming ->
                    val s = incoming.both()
                    toEnd(s.receive)
                    put(s.send, SendEnd.Finish)
                },
            opener = {
                val s = open()
                s.send.closeWrite()
                s.receive.stop(CODE)
            },
            allowance = allowance,
        )

    /** The same through the block form, which completes the stream when the block returns. */
    val neverUsedInBlock =
        OpenEnding(
            name = "opened and never used, closed by the block form",
            acceptor =
                OpenServing.Public { incoming ->
                    val s = incoming.both()
                    toEnd(s.receive)
                    put(s.send, SendEnd.Finish)
                },
            opener = { client.openStream { }.getOrElse { fail("a stream was not opened: $it") } },
        )

    /**
     * The client opens a stream, sends on it, and drops it: no read, no finish, no reset. The server's handler returns at once.
     * [OpenRun.keep] lists each so a test can end them later.
     */
    val dropped =
        OpenEnding(
            name = "stream dropped without a read or a close",
            acceptor = OpenServing.Public { },
            opener = {
                val s = open()
                put(s.send)
                keep(s)
            },
            limit = 10_000u,
            allowance = OpenLevel(Int.MAX_VALUE / 2, Int.MAX_VALUE / 2, Int.MAX_VALUE / 2, 1, Int.MAX_VALUE / 2, 1, Int.MAX_VALUE / 2),
        )

    /** Queued bytes at which the send is past the window and waiting: the queue's capacity. */
    private const val QUEUE_FULL = 64L * 1024

    private const val SMALL_WINDOW = 8L * 1024
}
