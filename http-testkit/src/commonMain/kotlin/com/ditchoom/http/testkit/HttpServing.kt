@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1Exchange
import com.ditchoom.http.h1.H1Server
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.ReceivedRequest
import com.ditchoom.http.h1.RequestEvents
import com.ditchoom.http.h1.Requests
import com.ditchoom.http.h1.ResponseContent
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * The server side of one accepted connection: an [H1Server] session whose requests are matched in [pool] and answered as recorded,
 * each after the time its recorded answer took.
 */
@OptIn(ExperimentalSansIoApi::class, ExperimentalHttpApi::class, com.ditchoom.transport.InternalSocketApi::class)
internal class HttpServing(
    private val pool: ExchangePool,
    private val run: AppReplay,
    private val memory: BufferFactory,
) {
    suspend fun serve(connection: TcpConnection) {
        val session = Session(Machines(), Limits.Default.withMaxInFlightOps(64), Reconnect.Never)
        val _ = session.runOn(connection.transport(run.config))
    }

    private inner class Machines : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            lateinit var server: H1Server
            server = H1Server(H1ServerSettings.Default, Asked(session) { server })
            return server
        }

        override fun verdict(end: Failure): Failure = end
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
                    content.forEachRun { copy.write(it, it.position(), it.remaining()) }
                    copy.resetForRead()
                    pieces += copy
                    content.close()
                }

                override fun contentEnded(
                    end: End,
                    trailers: Fields,
                ) {
                    if (end !is End.PeerFinished) return
                    val asked = RecordedHttpRequest(pool.authority, method, target, fields, bodyOf(pieces, memory))
                    when (val taken = pool.take(asked)) {
                        is Taken.Hit -> answer(taken.exchange.response, taken.exchange.took, session, server(), exchange)
                        is Taken.Miss -> {
                            answer(RecordedHttpResponse(404, emptyList(), HttpBody.Empty), Duration.ZERO, session, server(), exchange)
                            run.ledger.unknown(taken.problem)
                        }
                    }
                }

                override fun ended(end: End) = Unit
            }
        }
    }

    private fun answer(
        response: RecordedHttpResponse,
        took: Duration,
        session: Session,
        server: H1Server,
        exchange: H1Exchange,
    ) {
        val head = headOf(response)
        val content = ResponseBody(response.body)
        if (took <= Duration.ZERO) {
            val _ = server.respond(exchange, head, content)
            return
        }
        run.backgroundScope.launch {
            delay(took)
            val respond = Respond(server, exchange, head, content, session)
            session.reserve(respond, { }, { }) { place ->
                respond.seq = place
                val _ = session.submit(place)
            }
        }
    }

    private fun headOf(response: RecordedHttpResponse): ResponseHead {
        val fields = FieldList(memory)
        for (f in response.fields) {
            if (f.name.startsWith(":") || f.name.lowercase() in framing) continue
            fields.add(FieldName(f.name), f.value)
        }
        val size =
            when (val body = response.body) {
                HttpBody.Empty -> 0
                is HttpBody.Held -> body.size
            }
        fields.add(FieldName("content-length"), size.toString())
        return ResponseHead(Status(response.status), HttpVersion.Http11, fields)
    }

    /** Runs the response on the lane, at its time: the connection's own part of it is written by its next flush. */
    private class Respond(
        private val server: H1Server,
        private val exchange: H1Exchange,
        private val head: ResponseHead,
        private val content: ResponseContent,
        private val session: Session,
    ) : Op() {
        var seq: Seq = Seq(-1)

        override fun run(now: Nanos) {
            val _ = server.respond(exchange, head, content)
            val _ = session.settle(seq, OpResult(0))
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    /** The body, in one piece, then the end. */
    private class ResponseBody(
        private val body: HttpBody,
    ) : ResponseContent {
        private var step = if (body is HttpBody.Held) 0 else 1

        override fun writeTo(out: ContentOutlet) {
            if (step == 0) {
                val segments = byteSegmentsOfChunk((body as HttpBody.Held).read())
                if (out.piece(segments) == Put.Taken) step = 1 else segments.close()
            }
            if (step == 1 && out.finish(Fields.Empty) == Put.Taken) step = 2
        }
    }

    private companion object {
        /** The fields the connection writes itself. */
        val framing = setOf("content-length", "transfer-encoding", "connection", "keep-alive", "upgrade")
    }
}

internal fun bodyOf(
    pieces: List<PlatformBuffer>,
    memory: BufferFactory,
): HttpBody {
    val total = pieces.sumOf { it.remaining() }
    if (total == 0) return HttpBody.Empty
    val whole = memory.allocate(total.bytes)
    for (p in pieces) whole.write(p.slice())
    whole.resetForRead()
    return HttpBody.Held(whole)
}
