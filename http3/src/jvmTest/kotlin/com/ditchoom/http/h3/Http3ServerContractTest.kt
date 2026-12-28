@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Content
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.http.testkit.server.HttpServerContract
import com.ditchoom.http.testkit.server.ServerClient
import com.ditchoom.http.testkit.server.ServerRig
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The server contract every HTTP version answers ([HttpServerContract]), run against the HTTP/3 server over real quiche in virtual
 * time ([VirtualPair]) and this library's own client: one thread, one clock, no timing to depend on.
 */
class Http3ServerContractTest {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private class Rig(
        private val pair: VirtualPair,
        private val scope: CoroutineScope,
    ) : ServerRig {
        override val version: HttpVersion = HttpVersion.Http3
        override val internalErrorCode: Long = Http3ErrorCode.INTERNAL_ERROR
        override val memory: BufferFactory = BufferFactory.deterministic()

        override suspend fun <T> serving(
            onRequest: suspend ServerExchange.() -> Responded,
            block: suspend ServerClient.() -> T,
        ): T {
            // The test's own scope, as every virtual-pair test launches in: a handler that throws ends its exchange, not the scope.
            with(scope) {
                val accepted = async { pair.accept() }
                pair.runUntil(within = 60.seconds) { accepted.isCompleted }
                val server = accepted.await().public()
                val client = pair.client.connection.public()
                val serving = launch { server.serveHttp3 { onRequest() } }
                val result = CompletableDeferred<T>()
                val running =
                    launch {
                        client.overHttp3 { result.completeWith(runCatching { Client(this).block() }) }
                    }
                pair.runUntil(within = 120.seconds, ready = VirtualPair.ReadyCoroutines.GoFirst) { result.isCompleted }
                serving.cancel()
                running.cancel()
                return result.await()
            }
        }
    }

    private class Client(
        private val connection: Http3Connection,
    ) : ServerClient {
        override suspend fun call(
            method: Method,
            path: String,
            body: String,
        ): Heard {
            val content = BufferFactory.deterministic().allocate(body.length.coerceAtLeast(1).bytes)
            content.writeText(body, Utf8.Strict)
            content.resetForRead()
            val request =
                Http3Request(
                    method = method,
                    authority = Authority("localhost"),
                    path = RequestTarget(path),
                    body = if (body.isEmpty()) Http3Content.None else Http3Content.Bytes(content),
                )
            try {
                return try {
                    val response = connection.request(request)
                    try {
                        val whole =
                            response.body
                                .retainAll(64.MiB)
                                .orReturn { return Heard.Cut(cutCode(it)) }
                                .use { it.contiguous() }
                        val text = whole.readText(whole.remaining())
                        val trailers =
                            (response.trailers() as? Trailers.Received)?.fields?.let { f ->
                                (0 until f.size).map { f.name(it).text to f.value(it).let { v -> v.readText(v.remaining()) } }
                            }
                        val fields = response.headers
                        Heads.lastContentLength =
                            (0 until fields.size).firstOrNull { fields.name(it).text.equals("content-length", ignoreCase = true) }?.let {
                                fields.value(it).let { v -> v.readText(v.remaining()) }
                            }
                        Heard.Answer(response.status.code, text, trailers ?: emptyList())
                    } finally {
                        response.close()
                    }
                } catch (e: Http3StreamException) {
                    val reset = e.violation as? Http3Violation.StreamResetByPeer ?: fail("neither an answer nor a reset: $e")
                    Heard.Cut(reset.resetCode)
                }
            } finally {
                content.freeIfNeeded()
            }
        }
    }

    private companion object {
        fun cutCode(why: Failure): Long =
            when (why) {
                is End.PeerReset -> (why.code as? WireCode ?: fail("a reset without a code: $why")).wire
                is End.Threw ->
                    ((why.cause as? Http3StreamException)?.violation as? Http3Violation.StreamResetByPeer)?.resetCode
                        ?: fail("$why")
                else -> fail("neither whole nor reset: $why")
            }
    }

    private fun contract(row: suspend HttpServerContract.() -> Unit) =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair -> HttpServerContract(Rig(pair, this)).row() }

    @Test fun aWholeAnswerIsSentAndSaysHowManyBytesWentOut() = contract { aWholeAnswerIsSentAndSaysHowManyBytesWentOut() }

    @Test fun aHeadOnlyAnswerEndsTheResponseWithItsHead() = contract { aHeadOnlyAnswerEndsTheResponseWithItsHead() }

    @Test fun aStreamedAnswerIsEndedByTheReturnOfItsBlock() = contract { aStreamedAnswerIsEndedByTheReturnOfItsBlock() }

    @Test fun aStreamedAnswerWhoseLastWriteIsACodecWriteIsComplete() = contract { aStreamedAnswerWhoseLastWriteIsACodecWriteIsComplete() }

    @Test fun aRequestsContentReachesItsHandler() = contract { aRequestsContentReachesItsHandler() }

    @Test fun theRequestsHeadIsWhatTheClientSent() = contract { theRequestsHeadIsWhatTheClientSent() }

    @Test fun aSecondAnswerIsRefusedAndTheFirstOneStands() = contract { aSecondAnswerIsRefusedAndTheFirstOneStands() }

    @Test fun trailersEndTheResponseAfterItsBody() = contract { trailersEndTheResponseAfterItsBody() }

    @Test fun aHandlerThatThrewEndsOnlyItsOwnExchange() = contract { aHandlerThatThrewEndsOnlyItsOwnExchange() }

    @Test fun anInterimHeadIsWrittenBeforeTheFinalAnswer() = contract { anInterimHeadIsWrittenBeforeTheFinalAnswer() }

    @Test fun aFinalStatusIsNotAnInterimHead() = contract { aFinalStatusIsNotAnInterimHead() }

    @Test fun aHeadRequestRunsItsHandlerAndItsContentIsDropped() = contract { aHeadRequestRunsItsHandlerAndItsContentIsDropped() }

    @Test fun aHeadRequestsStreamedWritesAreTakenAndDropped() = contract { aHeadRequestsStreamedWritesAreTakenAndDropped() }

    @Test fun contentGivenToAStatusWithoutContentIsRefused() = contract { contentGivenToAStatusWithoutContentIsRefused() }

    @Test fun contentWrittenToAStatusWithoutContentFailsItsWrite() = contract { contentWrittenToAStatusWithoutContentFailsItsWrite() }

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
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val rig = Rig(pair, this)
            val content = rig.memory.allocate(5.bytes)
            content.writeText("hello", Utf8.Strict)
            content.resetForRead()
            Heads.lastContentLength = null
            rig.serving({ respond(ResponseHead(Status.Ok, HttpVersion.Http3, Fields.Empty), content) }) { call(Method.Head, "/length") }
            assertEquals("5", Heads.lastContentLength)
            content.freeIfNeeded()
        }
}

/** The Content-Length of the last head the client of this test heard, or null. */
private object Heads {
    var lastContentLength: String? = null
}
