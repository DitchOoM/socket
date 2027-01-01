@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.readText
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1Exchange
import com.ditchoom.http.h1.H1Server
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.ReceivedRequest
import com.ditchoom.http.h1.Requests
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** What one request is answered: [response], [took] after it was made, ended as [ends] says. */
internal class Answer(
    /** The recorded call it is, or [NO_CALL]. */
    val number: Int,
    val response: RecordedAnswer,
    val took: Duration,
    val ends: AnswerEnds,
) {
    companion object {
        const val NO_CALL = -1
    }
}

/** Who answers the requests of a server: a recording ([ReplayAnswers]), or a test's own words ([CannedServer]). */
internal interface Answers {
    val authority: String

    /** Asked once for each request that came whole. */
    fun answer(asked: RecordedHttpRequest): Reply

    /** The connection ended before the answer to call [number] was out. */
    fun giveBack(number: Int)
}

/** What a server does with a request. */
internal sealed interface Reply {
    class With(
        val answer: Answer,
    ) : Reply

    /** Nothing, for as long as the connection lives. */
    object Silence : Reply

    /** The connection ends without an answer. */
    object HangsUp : Reply
}

/** Where a server's connections run, and how one is cut. */
internal class ServingOn(
    val config: TransportConfig,
    val scope: CoroutineScope,
    val cut: (TcpConnection, AnswerEnd.Cut) -> Unit,
)

/** A recording's answers: matched in [pool], each after the time it took, and a request it does not hold is reported. */
internal class ReplayAnswers(
    private val pool: ExchangePool,
    private val run: AppReplay,
    private val ends: AnswerEnds,
) : Answers {
    override val authority: String get() = pool.authority

    override fun answer(asked: RecordedHttpRequest): Reply =
        when (val taken = pool.take(asked)) {
            is Taken.Hit -> Reply.With(Answer(taken.exchange.number, taken.exchange.response, taken.exchange.took, ends))
            is Taken.Miss -> {
                run.ledger.unknown(taken.problem)
                val notFound = RecordedHttpResponse(404, emptyList(), HttpBody.Empty)
                Reply.With(Answer(Answer.NO_CALL, notFound, Duration.ZERO, AnswerEnds.AsRecorded))
            }
        }

    override fun giveBack(number: Int) = pool.giveBack(number)
}

/** The server side of one accepted connection: an [H1Server] session whose requests are answered as [answers] says. */
@OptIn(
    ExperimentalSansIoApi::class,
    ExperimentalHttpApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalAtomicApi::class,
)
internal class HttpServing(
    private val answers: Answers,
    private val on: ServingOn,
    private val memory: BufferFactory,
    private val connection: TcpConnection,
) {
    /** The calls this connection took: when it ends, those whose answer was on its way are the recording's again (the network took them, not the app). */
    private val taken = AtomicReference<List<Answering>>(emptyList())

    suspend fun serve() {
        val session = Session(Machines(), Limits.Default.withMaxInFlightOps(64), Reconnect.Never)
        try {
            val _ = session.runOn(connection.transport(on.config))
        } finally {
            for (a in taken.load()) if (a.state.load() == AnswerState.Open) answers.giveBack(a.number)
        }
    }

    private inner class Machines : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            lateinit var server: H1Server
            server = H1Server(H1ServerSettings.Default, HttpServerOptions.Default, memory, Asked(session) { server })
            return server
        }

        override fun verdict(end: Failure): Failure = end
    }

    private fun addTaken(one: Answering) {
        while (true) {
            val was = taken.load()
            if (taken.compareAndSet(was, was + one)) break
        }
    }

    private inner class Asked(
        private val session: Session,
        private val server: () -> H1Server,
    ) : Requests {
        override fun request(
            request: ReceivedRequest,
            exchange: H1Exchange,
        ): RequestEvents {
            val method = request.method.token
            val target = request.target.text
            val fields =
                List(
                    request.fields.size,
                ) { i -> HttpField(request.fields.name(i).text, request.fields.value(i).let { it.readText(it.remaining()) }) }
            val pieces = ArrayList<PlatformBuffer>()
            return object : RequestEvents {
                override fun piece(content: ByteSegments) {
                    val copy =
                        memory.allocate(
                            content.size.inWholeBytes
                                .toInt()
                                .coerceAtLeast(1)
                                .bytes,
                        )
                    content.forEachRunInPlace { copy.write(it, it.position(), it.remaining()) }
                    copy.resetForRead()
                    pieces += copy
                    content.close()
                }

                override fun contentEnded(
                    end: End,
                    trailers: Fields,
                ) {
                    if (end !is End.PeerFinished) return
                    when (
                        val reply =
                            answers.answer(
                                RecordedHttpRequest(answers.authority, method, target, fields, bodyOf(pieces, memory)),
                            )
                    ) {
                        is Reply.With -> {
                            val answer = reply.answer
                            val mine = Answering(answer.number)
                            if (answer.number == Answer.NO_CALL) mine.state.store(AnswerState.Spent) else addTaken(mine)
                            when (val response = answer.response) {
                                is RecordedHttpResponse ->
                                    answer(response, answer.took, session, server(), exchange, mine, answer.ends)
                                is NoHttpAnswer -> noAnswer(response.end, answer.took, session, mine)
                            }
                        }
                        Reply.Silence -> Unit
                        Reply.HangsUp -> cut(session, AnswerEnd.Closed)
                    }
                }

                override fun ended(end: End) = Unit
            }
        }
    }

    /**
     * Answers [exchange] as [response] says, [took] after now: the head and the body's pieces at the times they came, then the end (finished,
     * or the loss that cut the answer). [mine] is told when the answer is done, one way or the other.
     */
    private fun answer(
        response: RecordedHttpResponse,
        took: Duration,
        session: Session,
        server: H1Server,
        exchange: H1Exchange,
        mine: Answering,
        ends: AnswerEnds,
    ) {
        val plan = Plan.of(response, took, ends, memory)
        val head = headOf(response, plan.framing)
        val ready = AtomicInt(0)
        val streaming = Streaming(plan, ready, mine) { how -> cut(session, how) }
        val content = if (plan.framing == Framing.NoContent) MessageContent.None else streaming
        if (content === MessageContent.None) mine.state.store(AnswerState.Spent)
        if (plan.first <= Duration.ZERO) {
            ready.store(plan.countDue(Duration.ZERO))
            val _ = server.respond(exchange, head, content)
            if (ready.load() < plan.pieces.size) on.scope.launch { tail(session, ready, plan, Duration.ZERO) }
            return
        }
        on.scope.launch {
            delay(plan.first)
            lane(session) {
                ready.store(plan.countDue(plan.first))
                val _ = server.respond(exchange, head, content)
            }
            tail(session, ready, plan, plan.first)
        }
    }

    /** The pieces that come after the ones the head came with: each at its time, and the lane woken to offer it. */
    private suspend fun tail(
        session: Session,
        ready: AtomicInt,
        plan: Plan,
        since: Duration,
    ) {
        var elapsed = since
        for (i in ready.load() until plan.pieces.size) {
            val at = plan.times[i]
            if (at > elapsed) delay(at - elapsed)
            elapsed = maxOf(elapsed, at)
            lane(session) { ready.store(i + 1) }
        }
    }

    /** The answer was cut at its recorded or chosen place: the stream is lost (or reset) after what was written has arrived. */
    private fun cut(
        session: Session,
        how: AnswerEnd.Cut,
    ) {
        on.scope.launch { lane(session) { on.cut(connection, how) } }
    }

    /** The call never had an answer: what ended it happens again, [took] after the request. */
    private fun noAnswer(
        how: AnswerEnd.Cut,
        took: Duration,
        session: Session,
        mine: Answering,
    ) {
        mine.state.store(AnswerState.Spent)
        on.scope.launch {
            delay(took)
            cut(session, how)
        }
    }

    /** Runs [action] on the session's lane, in its next pass. */
    private fun lane(
        session: Session,
        action: () -> Unit,
    ) {
        val act = Act(session, action)
        session.reserve(act, { }, { }) { place ->
            act.seq = place
            val _ = session.submit(place)
        }
    }

    private fun headOf(
        response: RecordedHttpResponse,
        framing: Framing,
    ): ResponseHead {
        val fields = FieldList(memory)
        for (f in response.fields) {
            if (f.name.startsWith(":") || f.name.lowercase() in ownFraming) continue
            fields.add(FieldName(f.name), f.value)
        }
        when (framing) {
            is Framing.Length -> fields.add(FieldName("content-length"), framing.bytes.toString())
            Framing.Chunked -> fields.add(FieldName("transfer-encoding"), "chunked")
            Framing.NoContent -> Unit
        }
        return ResponseHead(Status(response.status), HttpVersion.Http11, fields)
    }

    /** An op of the lane that runs [action] and settles. */
    private class Act(
        private val session: Session,
        private val action: () -> Unit,
    ) : Op() {
        var seq: Seq = Seq(-1)

        override fun run(now: Nanos) {
            action()
            val _ = session.settle(seq, OpResult(0))
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    /** The answer a taken exchange is given: [number] is the recorded call, and [state] says whether it ended in order or on purpose. */
    private class Answering(
        val number: Int,
    ) {
        val state = AtomicReference<AnswerState>(AnswerState.Open)
    }

    private sealed interface AnswerState {
        /** The answer is on its way: if the connection ends now, the network took it and the call is still the recording's to give. */
        data object Open : AnswerState

        /** The answer was finished, or cut on purpose: the call is spent. */
        data object Spent : AnswerState
    }

    /** How the head frames the body. */
    private sealed interface Framing {
        class Length(
            val bytes: Long,
        ) : Framing

        data object Chunked : Framing

        /** A status that has no content (204, 304): its head says no length (RFC 9110 section 8.6). */
        data object NoContent : Framing
    }

    /** How the answer ends. */
    private sealed interface Ending {
        data object Finish : Ending

        /** Cut after [after] body pieces. */
        class Cut(
            val after: Int,
            val how: AnswerEnd.Cut,
        ) : Ending
    }

    /** What an answer is served as: its head's framing, its pieces with their times, and its end. */
    private class Plan(
        val framing: Framing,
        val pieces: List<PlatformBuffer>,
        val times: List<Duration>,
        val ending: Ending,
        val first: Duration,
    ) {
        /** How many pieces came by [time]. */
        fun countDue(time: Duration): Int = times.count { it <= time }

        companion object {
            fun of(
                response: RecordedHttpResponse,
                took: Duration,
                ends: AnswerEnds,
                memory: BufferFactory,
            ): Plan {
                val body = response.body
                val total =
                    when (body) {
                        HttpBody.Empty -> 0
                        is HttpBody.Held -> body.size
                    }
                // The recorded reads, when they add up to the body: each a piece of its own at its own time. Else one piece, at the end.
                val recorded = response.pieces.isNotEmpty() && response.pieces.sumOf { it.size } == total
                val sizes =
                    if (recorded) {
                        response.pieces.map { it.size }
                    } else if (total > 0) {
                        listOf(total)
                    } else {
                        emptyList()
                    }
                val pieces = ArrayList<PlatformBuffer>(sizes.size)
                if (body is HttpBody.Held) {
                    val content = body.read()
                    for (size in sizes) {
                        val view = content.slice()
                        view.setLimit(view.position() + size)
                        val piece = memory.allocate(size.bytes)
                        piece.write(view)
                        piece.resetForRead()
                        pieces += piece
                        content.position(content.position() + size)
                    }
                }
                val times = if (recorded) response.pieces.map { it.at } else pieces.map { took }
                val ending: Ending =
                    when (ends) {
                        AnswerEnds.AsRecorded ->
                            when (val end = response.end) {
                                AnswerEnd.Whole -> Ending.Finish
                                is AnswerEnd.Cut -> Ending.Cut(pieces.size, end)
                            }
                        is AnswerEnds.CutAfter ->
                            if (ends.pieces >= pieces.size && pieces.isNotEmpty()) {
                                Ending.Finish
                            } else {
                                Ending.Cut(ends.pieces.coerceAtLeast(0), AnswerEnd.Lost(ends.why))
                            }
                    }
                val delivered =
                    when (ending) {
                        Ending.Finish -> pieces.size
                        is Ending.Cut -> ending.after
                    }
                val sent = pieces.take(delivered).sumOf { it.remaining() }
                val declared = declaredLength(response.fields)
                val framing =
                    when (ending) {
                        Ending.Finish -> if (response.status in noContent) Framing.NoContent else Framing.Length(total.toLong())
                        is Ending.Cut ->
                            when {
                                declared > sent -> Framing.Length(declared)
                                sent < total -> Framing.Length(total.toLong())
                                else -> Framing.Chunked
                            }
                    }
                val first = times.firstOrNull() ?: took
                return Plan(framing, pieces, times, ending, first)
            }

            private val noContent = setOf(204, 304)

            /** The Content-Length the recorded head declared, or -1 when it declared none. */
            private fun declaredLength(fields: List<HttpField>): Long {
                for (f in fields) {
                    if (f.name.lowercase() != "content-length") continue
                    val digits = f.value.trim().takeWhile { it in '0'..'9' }
                    return if (digits.isEmpty()) -1L else digits.toLong()
                }
                return -1L
            }
        }
    }

    /** The body, a piece at a time as each comes due, then the end (or nothing, where the answer is cut: the stream is lost there). */
    private class Streaming(
        private val plan: Plan,
        private val ready: AtomicInt,
        private val mine: Answering,
        private val cutHere: (AnswerEnd.Cut) -> Unit,
    ) : MessageContent {
        private var next = 0
        private var ended = false

        override fun writeTo(out: ContentOutlet) {
            while (next < plan.pieces.size && next < ready.load() && next < limit()) {
                val segments = byteSegmentsOfChunk(plan.pieces[next].slice())
                if (out.piece(segments) == Put.Taken) {
                    next++
                } else {
                    segments.close()
                    return
                }
            }
            if (ended) return
            when (val ending = plan.ending) {
                Ending.Finish ->
                    if (next == plan.pieces.size && out.finish(Fields.Empty) == Put.Taken) {
                        ended = true
                        mine.state.store(AnswerState.Spent)
                    }
                is Ending.Cut ->
                    if (next == ending.after) {
                        ended = true
                        mine.state.store(AnswerState.Spent)
                        cutHere(ending.how)
                    }
            }
        }

        private fun limit(): Int =
            when (val ending = plan.ending) {
                Ending.Finish -> plan.pieces.size
                is Ending.Cut -> ending.after
            }
    }

    private companion object {
        /** The fields the connection writes itself. */
        val ownFraming = setOf("content-length", "transfer-encoding", "connection", "keep-alive", "upgrade")
    }
}

@OptIn(com.ditchoom.io.InternalIoApi::class)
internal fun bodyOf(
    pieces: List<PlatformBuffer>,
    memory: BufferFactory,
): HttpBody {
    val total = pieces.sumOf { it.remaining() }
    if (total == 0) return HttpBody.Empty
    val whole = memory.allocate(total.bytes)
    for (p in pieces) p.copyRemainingTo(whole)
    whole.resetForRead()
    return HttpBody.Held(whole)
}
