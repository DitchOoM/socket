@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.client.whole.Cut
import com.ditchoom.http.client.whole.Framing
import com.ditchoom.http.client.whole.LocalCancel
import com.ditchoom.http.client.whole.Response
import com.ditchoom.http.client.whole.Taking
import com.ditchoom.http.client.whole.TestCall
import com.ditchoom.http.client.whole.TestRequest
import com.ditchoom.http.client.whole.Told
import com.ditchoom.http.client.whole.WholeResponseRig
import com.ditchoom.http.client.whole.WholeResponseSuite
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.assertEquals

/** [WholeResponseSuite] on HTTP/2's machine, with the call layer an HTTP/2 pool will have: pieces kept, handled or streamed. */
class WholeResponseH2Test : WholeResponseSuite() {
    override fun rig(): WholeResponseRig = H2Rig()

    override val framings: List<Framing> = H2Framing.entries

    override val cuts: List<Cut> = listOf(FIN, RESET, LOST, ENDED, StreamReset, LocalCancel(endsConnection = false))

    /** None: a stream's events go straight to its call. */
    override val points: List<Any> = emptyList()
}

/** RST_STREAM: the stream only, its connection goes on. */
private object StreamReset : Cut {
    override val isFrame get() = true

    override fun endsConnection(whole: Boolean) = false

    override fun toString() = "RST_STREAM"
}

private enum class H2Framing : Framing {
    EndStreamOnData {
        override fun frames(
            id: Int,
            content: ByteArray,
        ) = listOf(head(id), data(id, content.part(0, 6)), data(id, content.part(6, content.size), END_STREAM))
    },
    EmptyEndStream {
        override fun frames(
            id: Int,
            content: ByteArray,
        ) = listOf(head(id), data(id, content), data(id, ByteArray(0), END_STREAM))
    },
    ContentLength {
        override fun frames(
            id: Int,
            content: ByteArray,
        ) = listOf(head(id, content.size), data(id, content.part(0, 6)), data(id, content.part(6, content.size), END_STREAM))
    },
    Padded {
        override fun frames(
            id: Int,
            content: ByteArray,
        ) = listOf(head(id), frame(0x0, END_STREAM or 0x8, id, byteArrayOf(3) + content + ByteArray(3)))
    },
    Trailers {
        override fun frames(
            id: Int,
            content: ByteArray,
        ) = listOf(
            head(id),
            data(id, content),
            frame(0x1, END_STREAM or END_HEADERS, id, byteArrayOf(0, 1, 'x'.code.toByte(), 1, 'y'.code.toByte())),
        )
    }, ;

    abstract fun frames(
        id: Int,
        content: ByteArray,
    ): List<ByteArray>

    protected fun ByteArray.part(
        from: Int,
        to: Int,
    ) = copyOfRange(from, to)

    /** `:status: 200`, and `content-length` (a literal that names static entry 28) when there is one. */
    protected fun head(
        id: Int,
        length: Int = -1,
    ): ByteArray {
        val digits = length.toString().encodeToByteArray()
        val field = if (length < 0) ByteArray(0) else byteArrayOf(0x0f, 0x0d, digits.size.toByte()) + digits
        return frame(0x1, END_HEADERS, id, byteArrayOf(0x88.toByte()) + field)
    }

    protected fun data(
        id: Int,
        content: ByteArray,
        flags: Int = 0,
    ): ByteArray = frame(0x0, flags, id, content)
}

private const val END_STREAM = 0x1
private const val END_HEADERS = 0x4

private fun frame(
    type: Int,
    flags: Int,
    stream: Int,
    payload: ByteArray,
): ByteArray {
    val n = payload.size
    val head = byteArrayOf((n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte(), type.toByte(), flags.toByte())
    return head + int(stream) + payload
}

private fun int(v: Int): ByteArray = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

private class H2Rig : WholeResponseRig {
    private val connections = ArrayList<Connection>()
    private val sent = HashMap<Int, ArrayList<TestRequest>>()

    override fun at(
        point: Any,
        block: () -> Unit,
    ) = error("HTTP/2's machine has no such point: $point")

    override fun call(
        number: Int,
        taking: Taking,
        then: () -> Unit,
    ): TestCall {
        val call = H2Call(taking, then)
        val last = connections.lastOrNull()
        if (last == null || !last.begin(number, call)) {
            val fresh = Connection()
            connections.add(fresh)
            check(fresh.begin(number, call))
        }
        return call
    }

    override fun requests(number: Int): List<TestRequest> = sent[number].orEmpty()

    override fun assertNothingHeld() {
        for (c in connections) assertEquals(0, c.h.keptOutstanding, "pieces still held")
    }

    private inner class Connection {
        val client = H2Client(H2Settings.Default, Scheme.Http, BufferFactory.managed())
        val h = MachineHarness(client, VirtualClock(), 1 shl 16, 1 shl 16)
        var finished = false
        private val waiting = ArrayDeque<ByteArray>()
        private var inTurn = false

        init {
            h.room(1 shl 16)
            feed(frame(0x4, 0, 0, ByteArray(0)) + frame(0x4, 0x1, 0, ByteArray(0)))
        }

        /** Delivers [bytes], after the turn under way when a call made inside it answers. */
        fun feed(bytes: ByteArray) {
            waiting.addLast(bytes)
            turn {
                while (waiting.isNotEmpty() && !h.isEnded) deliver(waiting.removeFirst())
            }
        }

        fun flush() =
            turn {
                if (!h.isEnded) h.flush().let { }
            }

        private inline fun turn(run: () -> Unit) {
            if (inTurn) return
            inTurn = true
            run()
            inTurn = false
        }

        private fun deliver(bytes: ByteArray) {
            val buffer = BufferFactory.managed().allocate((maxOf(1, bytes.size)).bytes)
            for (b in bytes) buffer.writeByte(b)
            buffer.resetForRead()
            h.feed(buffer)
            h.discardOutput()
        }

        fun begin(
            number: Int,
            call: H2Call,
        ): Boolean {
            val fields = FieldList(BufferFactory.managed())
            fields.add(FieldName("host"), "h")
            val head = RequestHead(Method.Get, RequestTarget("/$number"), HttpVersion.Http2, fields)
            return client.send(head, MessageContent.None, call).fold({ stream ->
                call.sentOn(this, stream)
                flush()
                sent.getOrPut(number) { ArrayList() }.add(Asked(this, stream))
                true
            }, { false }, { false })
        }
    }

    private class Asked(
        private val conn: Connection,
        private val stream: H2Stream,
    ) : TestRequest {
        override val connection: Any get() = conn
        override val isOpen: Boolean get() = !conn.h.isEnded && !conn.finished

        override fun response(
            framing: Framing,
            content: String,
        ): Response {
            var bytes = ByteArray(0)
            val boundaries = HashSet<Int>()
            for (f in (framing as H2Framing).frames(stream.id, content.encodeToByteArray())) {
                boundaries.add(bytes.size)
                bytes += f
            }
            boundaries.add(bytes.size)
            return Response(bytes, boundaries)
        }

        override fun send(bytes: ByteArray) = conn.feed(bytes)

        override fun cut(cut: Cut) {
            if (!isOpen) return
            when (cut) {
                FIN -> {
                    conn.finished = true
                    conn.h.finish()
                }
                RESET -> conn.h.end(End.PeerReset(EndCode.None))
                LOST -> conn.h.lose()
                ENDED -> conn.h.end(End.PeerFinished)
                StreamReset -> conn.feed(frame(0x3, 0, stream.id, int(0x2)))
                else -> error("no such cut: $cut")
            }
        }
    }

    /** The call layer of one HTTP/2 stream: success is [End.PeerFinished] and nothing else. */
    private class H2Call(
        private val taking: Taking,
        private val then: () -> Unit,
    ) : TestCall,
        ResponseEvents<ReceivedHead> {
        private val whole = StringBuilder()
        private val text = StringBuilder()
        private val body = LentContent(BufferFactory.managed(), VirtualClock())
        private var state: Told = Told.Waiting
        private var leave: () -> Unit = {}
        private val streamed =
            LaunchedCall({ got ->
                val end = body.pieces { got.append(it.readString()) }
                if (end == End.PeerFinished) Outcome.Ok else Outcome.failed(end)
            }, { if (taking == Taking.OnCaller) then() })

        override val told: Told get() = if (taking == Taking.OnCaller) streamed.told else state
        override val got: String get() = if (taking == Taking.OnCaller) streamed.got else text.toString()

        fun sentOn(
            conn: Connection,
            stream: H2Stream,
        ) {
            leave = {
                conn.client.cancel(stream)
                conn.flush()
            }
        }

        override fun cancel() {
            if (told != Told.Waiting) return
            if (taking == Taking.OnCaller) streamed.cancel() else state = Told.Failed("cancelled")
            leave()
        }

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) {
            when (taking) {
                Taking.OnCaller -> body.deliver(content)
                Taking.Whole -> content.takeInto(whole)
            }
        }

        private fun ByteSegments.takeInto(to: StringBuilder) {
            forEachRunInPlace { to.append(it.ascii()) }
            close()
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            if (taking == Taking.OnCaller) return body.ended(end)
            if (state != Told.Waiting) return
            if (end == End.PeerFinished) text.append(whole)
            state = if (end == End.PeerFinished) Told.Ok else Told.Failed("$end")
            then()
        }
    }
}
