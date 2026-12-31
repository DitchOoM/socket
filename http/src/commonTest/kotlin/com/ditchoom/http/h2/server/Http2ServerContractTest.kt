@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.client.raw
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.client.Http2Connection
import com.ditchoom.http.h2.client.Http2Response
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.servedBy
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.http.testkit.server.HttpServerContract
import com.ditchoom.http.testkit.server.ServerClient
import com.ditchoom.http.testkit.server.ServerRig
import com.ditchoom.http.testkit.server.UnreadAnswer
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.contract.ByteOutContract
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** The server contract every HTTP version answers ([HttpServerContract]), run against the HTTP/2 server over loopback TCP and this library's own client. */
class Http2ServerContractTest {
    internal object Rig : ServerRig {
        /** The Content-Length of the last head a client of this rig heard, or null. */
        var lastContentLength: String? = null

        override val version: HttpVersion = HttpVersion.Http2
        override val internalErrorCode: Long = H2Code.InternalError.wire
        override val cancelCode: Long = H2Code.Cancel.wire
        override val memory: BufferFactory = BufferFactory.managed()
        override val clock: Clock get() = TransportConfig.Default.clock

        override suspend fun <T> serving(
            onRequest: suspend ServerExchange.() -> Responded,
            block: suspend ServerClient.() -> T,
        ): T {
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
            val server =
                owner
                    .bindHttp2(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ServerTls.Plaintext)
                    .servedBy {
                        onRequest()
                    }.fold({ it }, { fail("bind failed: $it") })
            val transport = TcpConnection.transport(Dial("127.0.0.1", server.port), ClientTls.Plaintext, config = TransportConfig.Default)
            val connection =
                owner
                    .connectHttp2(
                        transport,
                        Origin.Http("127.0.0.1", server.port),
                    ).fold({ it }, { fail("connect failed: $it") })
            try {
                return Client(connection).block()
            } finally {
                owner.shutdown()
            }
        }
    }

    internal class Client(
        private val connection: Http2Connection,
    ) : ServerClient {
        override suspend fun call(
            method: Method,
            path: String,
            body: String,
        ): Heard {
            val content = body
            val head = RequestHead(method, RequestTarget(path), HttpVersion.Http2, FieldList(BufferFactory.managed()))
            val response: Outcome<Http2Response, Failure> =
                if (body.isEmpty()) {
                    connection.send(head).fold({ it }, { fail("send failed: $it") }).response()
                } else {
                    connection
                        .exchange(head) {
                            this.body.write { writeText(content) }.fold({}, { fail("write failed: $it") })
                            this.body.closeWrite().fold({}, { fail("close failed: $it") })
                            response().fold({ read(it) }, { Heard.Cut(cutCode(it)) })
                        }.fold({ return it }, { fail("exchange failed: $it") })
                }
            return response.fold({ read(it) }, { Heard.Cut(cutCode(it)) })
        }

        override suspend fun <T> unread(
            path: String,
            block: suspend UnreadAnswer.() -> T,
        ): T {
            val head = RequestHead(Method.Get, RequestTarget(path), HttpVersion.Http2, FieldList(BufferFactory.managed()))
            val answered =
                connection
                    .send(head)
                    .fold({ it }, { fail("send failed: $it") })
                    .response()
                    .fold({ it }, { fail("no head: $it") })
            return block(
                object : UnreadAnswer {
                    override suspend fun read(): Heard = read(answered)

                    override suspend fun reset() = answered.close()
                },
            )
        }

        /** A request whose content [write] writes on the connection's own stream, and what an echo of it answers. */
        suspend fun echoed(write: suspend ByteOutContract.() -> String): Pair<String, Heard> {
            val head = RequestHead(Method.Post, RequestTarget("/echo"), HttpVersion.Http2, FieldList(BufferFactory.managed()))
            return connection
                .exchange(head) {
                    val sent = ByteOutContract(this.body).write()
                    this.body.closeWrite().fold({}, { fail("close failed: $it") })
                    ByteOutContract(this.body).aWriteThatIsRefusedLeavesItsBufferAsItWas()
                    sent to response().fold({ read(it) }, { Heard.Cut(cutCode(it)) })
                }.fold({ it }, { fail("exchange failed: $it") })
        }

        private suspend fun read(answered: Http2Response): Heard {
            val text = StringBuilder()
            val end = answered.body.readEach { text.append(readString()) }
            if (end != End.PeerFinished) return Heard.Cut(cutCode(end)).also { answered.close() }
            val trailers =
                (answered.trailers() as? Trailers.Received)?.fields?.let { f ->
                    (0 until f.size).map { f.name(it).text to f.value(it).let { v -> v.readText(v.remaining()) } }
                }
            val fields = answered.head.fields
            Rig.lastContentLength =
                (0 until fields.size).firstOrNull { fields.name(it).text.equals("content-length", ignoreCase = true) }?.let {
                    fields.value(it).let { v -> v.readText(v.remaining()) }
                }
            answered.close()
            return Heard.Answer(answered.head.status.code, text.toString(), trailers ?: emptyList())
        }

        private fun cutCode(failure: Failure): Long =
            (
                ((failure.raw() as? End.PeerReset)?.code as? WireCode)
                    ?: fail("neither an answer nor a reset: $failure")
            ).wire
    }

    private fun contract(block: suspend HttpServerContract.() -> Unit) =
        runTest {
            withContext(Dispatchers.Default) { withTimeout(30.seconds) { HttpServerContract(Rig).block() } }
        }

    @Test fun aWholeAnswerIsSentAndSaysHowManyBytesWentOut() = contract { aWholeAnswerIsSentAndSaysHowManyBytesWentOut() }

    @Test fun aHeadOnlyAnswerEndsTheResponseWithItsHead() = contract { aHeadOnlyAnswerEndsTheResponseWithItsHead() }

    @Test fun aStreamedAnswerIsEndedByTheReturnOfItsBlock() = contract { aStreamedAnswerIsEndedByTheReturnOfItsBlock() }

    @Test fun aStreamedAnswerThatEndsWithAQueuedMessageIsComplete() = contract { aStreamedAnswerThatEndsWithAQueuedMessageIsComplete() }

    @Test fun aRequestsContentReachesItsHandler() = contract { aRequestsContentReachesItsHandler() }

    @Test fun theRequestsHeadIsWhatTheClientSent() = contract { theRequestsHeadIsWhatTheClientSent() }

    @Test fun aSecondAnswerIsRefusedAndTheFirstOneStands() = contract { aSecondAnswerIsRefusedAndTheFirstOneStands() }

    @Test fun trailersEndTheResponseAfterItsBody() = contract { trailersEndTheResponseAfterItsBody() }

    @Test fun aHandlerThatThrewEndsOnlyItsOwnExchange() = contract { aHandlerThatThrewEndsOnlyItsOwnExchange() }

    @Test fun anInterimHeadIsWrittenBeforeTheFinalAnswer() = contract { anInterimHeadIsWrittenBeforeTheFinalAnswer() }

    @Test fun anInterimHeadAfterTheAnswerIsRefused() = contract { anInterimHeadAfterTheAnswerIsRefused() }

    @Test fun anAnswerNeedsOnlyItsStatus() = contract { anAnswerNeedsOnlyItsStatus() }

    @Test fun aFinalStatusIsNotAnInterimHead() = contract { aFinalStatusIsNotAnInterimHead() }

    @Test fun aHeadRequestRunsItsHandlerAndItsContentIsDropped() = contract { aHeadRequestRunsItsHandlerAndItsContentIsDropped() }

    @Test fun aHeadRequestsStreamedWritesAreTakenAndDropped() = contract { aHeadRequestsStreamedWritesAreTakenAndDropped() }

    @Test fun contentGivenToAStatusWithoutContentIsRefused() = contract { contentGivenToAStatusWithoutContentIsRefused() }

    @Test fun contentWrittenToAStatusWithoutContentFailsItsWrite() = contract { contentWrittenToAStatusWithoutContentFailsItsWrite() }

    /** The content of a request on [Http2Connection] is a [com.ditchoom.io.ByteOut] as any other. */
    @Test
    fun theContentOfARequestTakesEveryByteOnce() =
        runTest {
            withContext(Dispatchers.Default) {
                val rows =
                    listOf<suspend ByteOutContract.() -> String>(
                        { everyWriteLeavesItsBufferAtItsLimit() },
                        { everyCopyMovesEachByteOnce() },
                    )
                Rig.serving({
                    val text = StringBuilder()
                    request.body.readEach { text.append(readString()) }
                    val content = text.toString()
                    respond(
                        ResponseHead(Status(200), HttpVersion.Http2, Fields.Empty),
                    ) { write { writeText(content) }.fold({ }, { fail("$it") }) }
                }) {
                    for (row in rows) {
                        val (sent, heard) = (this as Client).echoed(row)
                        assertEquals(sent, (heard as Heard.Answer).body)
                    }
                }
            }
        }

    @Test fun everyWriteIntoTheAnswerLeavesItsBufferAtItsLimit() = contract { everyWriteIntoTheAnswerLeavesItsBufferAtItsLimit() }

    @Test fun everyCopyIntoTheAnswerMovesEachByteOnce() = contract { everyCopyIntoTheAnswerMovesEachByteOnce() }

    @Test fun whatIsDroppedOfAnAnswerToAHeadRequestWasTaken() = contract { whatIsDroppedOfAnAnswerToAHeadRequestWasTaken() }

    @Test fun aWriteTheAnswerRefusesLeavesItsBufferAsItWas() = contract { aWriteTheAnswerRefusesLeavesItsBufferAsItWas() }

    @Test fun whatAReadOfTheRequestLeavesIsTheNextReads() = contract { whatAReadOfTheRequestLeavesIsTheNextReads() }

    @Test fun aCopyIntoTheAnswerSendsEveryByteOnce() = contract { aCopyIntoTheAnswerSendsEveryByteOnce() }

    @Test fun aCopyOfTheRequestIntoTheAnswerEchoesItOnce() = contract { aCopyOfTheRequestIntoTheAnswerEchoesItOnce() }

    @Test fun aCopyIntoTheAnswerToAHeadRequestRunsToItsEnd() = contract { aCopyIntoTheAnswerToAHeadRequestRunsToItsEnd() }

    @Test fun aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() = contract { aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() }

    @Test fun aFinishAfterACancelledWriteNeverEndsAPartOfAnAnswer() = contract { aFinishAfterACancelledWriteNeverEndsAPartOfAnAnswer() }

    @Test fun aWriteCancelledBehindAnotherLeavesNothingOfItself() = contract { aWriteCancelledBehindAnotherLeavesNothingOfItself() }

    @Test fun twoLongWritesDoNotMix() = contract { twoLongWritesDoNotMix() }

    @Test fun aHeadRequestsAnswerHasTheContentLengthItsContentWouldHave() =
        contract {
            Rig.lastContentLength = null
            val content = Rig.memory.allocate(5.bytes)
            content.writeText("hello", Utf8.Strict)
            content.resetForRead()
            Rig.serving({ respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty), content) }) {
                call(Method.Head, "/length")
            }
            assertEquals("5", Rig.lastContentLength)
        }
}
